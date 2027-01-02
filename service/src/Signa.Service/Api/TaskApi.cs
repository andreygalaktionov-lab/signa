using System.Text.Json;
using Npgsql;

namespace Signa.Service.Api;

public sealed record TakeRequest(Guid? User);

public sealed record FinishRequest(Guid Uuid, Guid? User, List<long>? ConfirmedDiscrepancies, string? Comment = null);

public sealed record CollectionRequest(Guid Uuid, string? Number, Guid? User);

public sealed record TaskListItem(
    Guid Uuid, string Kind, string Number, DateOnly? Date, string? Warehouse, string? Counterparty, string Status, int Version,
    bool MultiExecutor, int Lines, decimal Fact, decimal? Plan, List<string> Executors);

/// <param name="Added">true — строка добавлена сканом («товар не из задания»); у строк документа поля нет.</param>
public sealed record TaskLineOut(long Id, long Item, long? Variant, long? Package, decimal? Plan, decimal Fact, bool Removed, bool? Added = null);
public sealed record ItemOut(long Id, string Code, string? Article, string Name, string? Unit, bool UsesMarking, bool? Measured);
public sealed record PackageOut(long Id, long Item, string Name, decimal Factor);
public sealed record BarcodeOut(long Id, string Value, long Item, long? Package);
public sealed record ExecutorOut(string Device, string? User);

public sealed record FullTask(
    Guid Uuid, int Version, string Kind, string Number, DateOnly? Date, string? Warehouse, string? Counterparty, string Status,
    bool MultiExecutor, JsonElement Settings, List<TaskLineOut> Lines, List<ItemOut> Items, List<PackageOut> Packages,
    List<BarcodeOut> Barcodes, List<ExecutorOut> Executors);

public sealed record FinishLine(long Line, decimal? Plan, decimal Fact);
public sealed record FinishResponse(Guid Uuid, string Status, DateTimeOffset FinishedAt, List<FinishLine> Lines);

/// <summary>
/// Задания на ТСД (contracts/tsd-api-v1.md «Задания»): список, взять, выйти, обновить, завершить; документы «Сбор ШК»,
/// созданные на ТСД. Занятость проверяется в одной транзакции с блокировкой задания (select … for update).
/// </summary>
public static class TaskApi
{
    private static readonly string[] Closed = ["finished", "sending", "done", "error", "cancelled"];
    private const int MaxComment = 500;

    /// <summary>Настройка панели «Показывать план на ТСД по умолчанию» (по умолчанию false — слепой пересчёт).</summary>
    public const string ShowPlanDefaultKey = "tsd.show_plan_default";

    /// <summary>SQL-выражение: значение настройки <see cref="ShowPlanDefaultKey"/> (нет строки — false).</summary>
    internal const string ShowPlanDefaultSql =
        "coalesce((select s.value::boolean from setting s where s.key = 'tsd.show_plan_default' and s.scope = 'global'), false)";

    /// <summary>
    /// Значения по умолчанию к task.settings: план — по настройке панели (у инвентаризации по умолчанию слепой пересчёт);
    /// manual_qty / shortage / foreign — настройки операции (<see cref="OpSettings"/>, панель «Настройки»). Ключи в
    /// task.settings (панель, колонка Excel) — поверх.
    /// </summary>
    private static string DefaultSettings(string kind, bool showPlanDefault, OpSettings op) => kind switch
    {
        "collect" => """{"qty_input":"scan_plus_one"}""",
        _ => JsonSerializer.Serialize(new Dictionary<string, object>
        {
            ["show_plan"] = kind != "inventory" || showPlanDefault,
            ["foreign"] = op.Foreign,
            ["manual_qty"] = op.ManualQty,
            ["shortage"] = op.Shortage,
            ["over"] = op.Over,
            ["comment"] = op.Comment,
            ["qty_input"] = "scan_plus_one",
        }),
    };

    public static async Task<List<TaskListItem>> ListAsync(NpgsqlDataSource ds, string? kind, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand($$"""
            select t.uuid, t.kind, t.number, t.doc_date, w.name, t.counterparty, t.status, t.version, t.multi_executor,
                   coalesce(l.n, 0), coalesce(l.fact, 0), l.plan, coalesce(x.names, '{}'),
                   coalesce((t.settings->>'show_plan')::boolean, case when t.kind = 'inventory' then {{ShowPlanDefaultSql}} else true end)
            from task t
            left join warehouse w on w.id = t.warehouse_id
            left join lateral (select count(*)::int as n, sum(fact) as fact, sum(plan) as plan
                               from task_line where task_id = t.id and not removed) l on true
            left join lateral (select array_agg(d.name || coalesce(' / ' || u.name, '') order by e.id) as names
                               from task_executor e join device d on d.id = e.device_id left join app_user u on u.id = e.user_id
                               where e.task_id = t.id and e.released_at is null) x on true
            where t.status in ('new', 'in_progress', 'paused') and ($1::text is null or t.kind = $1)
            order by case when t.kind in {{OpSettings.OneDeviceSql}} then t.doc_date end, t.doc_date desc nulls last, t.id desc
            limit 500
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)kind ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text });
        var list = new List<TaskListItem>();
        await using var r = await cmd.ExecuteReaderAsync(ct);
        while (await r.ReadAsync(ct))
        {
            list.Add(new TaskListItem(r.GetGuid(0), r.GetString(1), r.GetString(2), r.IsDBNull(3) ? null : r.GetFieldValue<DateOnly>(3),
                Str(r, 4), Str(r, 5), r.GetString(6), r.GetInt32(7), r.GetBoolean(8), r.GetInt32(9), r.GetDecimal(10),
                r.GetBoolean(13) && !r.IsDBNull(11) ? r.GetDecimal(11) : null, r.GetFieldValue<string[]>(12).ToList()));
        }
        return list;
    }

    public static async Task<FullTask> TakeAsync(NpgsqlDataSource ds, DeviceContext dev, Guid uuid, TakeRequest? req, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using (var tx = await c.BeginTransactionAsync(ct))
        {
            var (id, status, multi) = await LockAsync(c, tx, uuid, ct);
            if (Closed.Contains(status)) throw ClosedError(status);
            if (!multi) await ThrowIfTakenAsync(c, tx, id, dev.Id, ct);
            await using var take = new NpgsqlCommand("""
                insert into task_executor (task_id, user_id, device_id)
                values ($1, (select id from app_user where uuid = $3 and active and not deleted), $2)
                on conflict (task_id, device_id) where released_at is null do nothing;
                """, c, tx);
            take.Parameters.Add(new NpgsqlParameter { Value = id });
            take.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
            take.Parameters.Add(new NpgsqlParameter { Value = (object?)req?.User ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid });
            await take.ExecuteNonQueryAsync(ct);
            await SetStatusAsync(c, tx, id, "in_progress", ct);
            await tx.CommitAsync(ct);
        }
        return (await LoadAsync(c, uuid, ct))!;
    }

    public static async Task<object> ReleaseAsync(NpgsqlDataSource ds, DeviceContext dev, Guid uuid, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        var (id, status, _) = await LockAsync(c, tx, uuid, ct);
        await using var cmd = new NpgsqlCommand("""
            update task_executor set released_at = now() where task_id = $1 and device_id = $2 and released_at is null;
            """, c, tx);
        cmd.Parameters.Add(new NpgsqlParameter { Value = id });
        cmd.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
        await cmd.ExecuteNonQueryAsync(ct);
        if (status == "in_progress")
        {
            await using var left = new NpgsqlCommand("select count(*) from task_executor where task_id = $1 and released_at is null", c, tx);
            left.Parameters.Add(new NpgsqlParameter { Value = id });
            if ((long)(await left.ExecuteScalarAsync(ct))! == 0)
            {
                await SetStatusAsync(c, tx, id, "paused", ct);
                status = "paused";
            }
        }
        await tx.CommitAsync(ct);
        return new { uuid, status };
    }

    /// <summary>Завершить: идемпотентно по uuid запроса. Результат — в outbox: задание из 1С забирает 1С (OneCApi), остальные — выгрузка в Excel.</summary>
    public static async Task<FinishResponse> FinishAsync(NpgsqlDataSource ds, DeviceContext dev, Guid uuid, FinishRequest? req, CancellationToken ct)
    {
        if (req == null || req.Uuid == Guid.Empty) throw ApiException.Validation("uuid", "uuid");
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        long id;
        string status, kind;
        Guid? finishUuid;
        await using (var q = new NpgsqlCommand("select id, status, finish_uuid, kind from task where uuid = $1 for update", c, tx))
        {
            q.Parameters.Add(new NpgsqlParameter { Value = uuid });
            await using var r = await q.ExecuteReaderAsync(ct);
            if (!await r.ReadAsync(ct)) throw ApiException.NotFound("task");
            (id, status, finishUuid, kind) = (r.GetInt64(0), r.GetString(1), r.IsDBNull(2) ? null : r.GetGuid(2), r.GetString(3));
        }
        if (finishUuid != req.Uuid)
        {
            if (Closed.Contains(status)) throw ClosedError(status);
            // Настройки операции (панель «Настройки»): «Недобор: запретить завершение» — отказ, пока есть недостача.
            // Подтверждённый на ТСД список сохраняется (task_line.confirmed_*), но не требуется: сводку и явное
            // подтверждение показывает ТСД; при нескольких исполнителях факт мог измениться после сводки.
            if (OpSettings.OneDevice(kind)) await ThrowIfTakenAsync(c, tx, id, dev.Id, ct); // заказ уже у другого ТСД
            var settings = await OpSettings.LoadAsync(c, tx, kind, ct);
            var (disc, _) = await Discrepancies.LoadAsync(c, tx, id, ct);
            if (Discrepancies.Blocked(settings, disc) is { } blocked)
            {
                var shortage = blocked == Discrepancies.ShortageBlocked;
                throw new ApiException(409, shortage ? "shortage_forbidden" : "over_forbidden", blocked,
                    new Dictionary<string, string> { ["lines"] = disc.Count(d => d.Kind == "shortage" == shortage).ToString(System.Globalization.CultureInfo.InvariantCulture) });
            }
            await using var f = new NpgsqlCommand("""
                with t as (
                    update task set status = 'finished', finished_at = now(), finish_uuid = $2, finished_device_id = $3, finish_comment = $6 where id = $1
                    returning id, uuid, kind, number, source),
                x as (update task_executor set released_at = now() where task_id = $1 and released_at is null),
                l as (update task_line set confirmed_at = now(), confirmed_user_id = (select id from app_user where uuid = $4)
                      where task_id = $1 and id = any($5))
                insert into outbox (uuid, task_id, target, payload)
                select $2, t.id, case when t.source = '1c' then '1c' else 'excel' end, jsonb_build_object('task', t.uuid, 'kind', t.kind, 'number', t.number, 'device', $3::bigint) from t
                on conflict (uuid) do nothing
                """, c, tx);
            f.Parameters.Add(new NpgsqlParameter { Value = id });
            f.Parameters.Add(new NpgsqlParameter { Value = req.Uuid });
            f.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
            f.Parameters.Add(new NpgsqlParameter { Value = (object?)req.User ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid });
            f.Parameters.Add(new NpgsqlParameter { Value = (req.ConfirmedDiscrepancies ?? []).ToArray() });
            var comment = req.Comment?.Trim();
            f.Parameters.Add(new NpgsqlParameter
            {
                Value = string.IsNullOrEmpty(comment) ? DBNull.Value : comment.Length > MaxComment ? comment[..MaxComment] : comment,
                NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text,
            });
            await f.ExecuteNonQueryAsync(ct);
            await using var audit = new NpgsqlCommand("""
                insert into audit_log (user_id, actor, action, details)
                select (select id from app_user where uuid = $2), 'device', 'task.finish',
                       jsonb_build_object('task', $1::bigint, 'device', $3::bigint, 'confirmed', to_jsonb($4::bigint[]),
                                          'shortage', $5::int, 'surplus', $6::int, 'foreign', $7::int)
                """, c, tx);
            audit.Parameters.Add(new NpgsqlParameter { Value = id });
            audit.Parameters.Add(new NpgsqlParameter { Value = (object?)req.User ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid });
            audit.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
            audit.Parameters.Add(new NpgsqlParameter { Value = (req.ConfirmedDiscrepancies ?? []).ToArray() });
            audit.Parameters.Add(new NpgsqlParameter { Value = disc.Count(d => d.Kind == "shortage") });
            audit.Parameters.Add(new NpgsqlParameter { Value = disc.Count(d => d.Kind == "surplus") });
            audit.Parameters.Add(new NpgsqlParameter { Value = disc.Count(d => d.Kind == "foreign") });
            await audit.ExecuteNonQueryAsync(ct);
        }
        await using var res = new NpgsqlCommand("""
            select t.status, t.finished_at, l.id, l.plan, l.fact
            from task t left join task_line l on l.task_id = t.id and not l.removed
            where t.id = $1 order by l.line_no
            """, c, tx);
        res.Parameters.Add(new NpgsqlParameter { Value = id });
        var lines = new List<FinishLine>();
        string st = "";
        DateTime at = default;
        await using (var r = await res.ExecuteReaderAsync(ct))
        {
            while (await r.ReadAsync(ct))
            {
                st = r.GetString(0);
                at = r.GetDateTime(1);
                if (!r.IsDBNull(2)) lines.Add(new FinishLine(r.GetInt64(2), r.IsDBNull(3) ? null : r.GetDecimal(3), r.GetDecimal(4)));
            }
        }
        await tx.CommitAsync(ct);
        return new FinishResponse(uuid, st, new DateTimeOffset(at, TimeSpan.Zero), lines);
    }

    /// <summary>Документ «Сбор ШК», созданный на ТСД (docs/spec/lite-scope.md): идемпотентно по uuid.</summary>
    public static async Task<FullTask> CreateCollectionAsync(NpgsqlDataSource ds, DeviceContext dev, CollectionRequest? req, CancellationToken ct)
    {
        if (req == null || req.Uuid == Guid.Empty) throw ApiException.Validation("uuid", "uuid");
        var number = string.IsNullOrWhiteSpace(req.Number)
            ? $"{dev.Name}/{DateTime.UtcNow:yyyyMMdd-HHmmss}"
            : req.Number.Trim().Length > 100 ? req.Number.Trim()[..100] : req.Number.Trim();
        await using var c = await ds.OpenConnectionAsync(ct);
        await using (var tx = await c.BeginTransactionAsync(ct))
        {
            await using var cmd = new NpgsqlCommand("""
                with t as (
                    insert into task (uuid, kind, source, number, doc_date, status, multi_executor, warehouse_id)
                    values ($1, 'collect', 'tsd', $2, current_date, 'in_progress', false,
                            (select id from warehouse where source = 'excel' and ext_id = '' limit 1))
                    on conflict (uuid) do nothing
                    returning id)
                insert into task_executor (task_id, user_id, device_id)
                select t.id, (select id from app_user where uuid = $4 and active and not deleted), $3 from t
                """, c, tx);
            cmd.Parameters.Add(new NpgsqlParameter { Value = req.Uuid });
            cmd.Parameters.Add(new NpgsqlParameter { Value = number });
            cmd.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
            cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)req.User ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid });
            await cmd.ExecuteNonQueryAsync(ct);
            await tx.CommitAsync(ct);
        }
        var task = await LoadAsync(c, req.Uuid, ct);
        if (task == null || task.Kind != "collect") throw ApiException.Validation("uuid_taken", "uuid");
        return task;
    }

    public static async Task<object> GetAsync(NpgsqlDataSource ds, Guid uuid, int? version, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        if (version != null)
        {
            await using var v = new NpgsqlCommand("select version, status from task where uuid = $1", c);
            v.Parameters.Add(new NpgsqlParameter { Value = uuid });
            await using var r = await v.ExecuteReaderAsync(ct);
            if (!await r.ReadAsync(ct)) throw ApiException.NotFound("task");
            if (r.GetInt32(0) == version) return new { uuid, version, status = r.GetString(1), unchanged = true };
        }
        return await LoadAsync(c, uuid, ct) ?? throw ApiException.NotFound("task");
    }

    /// <summary>Полное задание: строки, товары, упаковки и штрихкоды товаров задания — одним обращением (NpgsqlBatch).</summary>
    internal static async Task<FullTask?> LoadAsync(NpgsqlConnection c, Guid uuid, CancellationToken ct)
    {
        await using var b = new NpgsqlBatch(c);
        void Add(string sql)
        {
            var cmd = new NpgsqlBatchCommand(sql);
            cmd.Parameters.Add(new NpgsqlParameter { Value = uuid });
            b.BatchCommands.Add(cmd);
        }
        Add($$"""
            select t.uuid, t.version, t.kind, t.number, t.doc_date, w.name, t.counterparty, t.status, t.multi_executor, t.settings::text,
                   {{ShowPlanDefaultSql}}
            from task t left join warehouse w on w.id = t.warehouse_id where t.uuid = $1
            """);
        Add("""
            select l.id, l.item_id, l.variant_id, l.package_id, l.plan, l.fact, l.removed, l.ext_line_id is null and l.plan is null
            from task t join task_line l on l.task_id = t.id where t.uuid = $1 order by l.line_no
            """);
        Add("""
            select i.id, i.code, i.article, i.name, i.unit_name, i.uses_marking, i.measured from item i
            where i.id in (select l.item_id from task t join task_line l on l.task_id = t.id where t.uuid = $1) order by i.id
            """);
        Add("""
            select p.id, p.item_id, p.name, p.factor from package p
            where not p.deleted and p.item_id in (select l.item_id from task t join task_line l on l.task_id = t.id where t.uuid = $1)
            order by p.id
            """);
        Add("""
            select b.id, b.value, b.item_id, b.package_id from barcode b
            where not b.deleted and b.item_id in (select l.item_id from task t join task_line l on l.task_id = t.id where t.uuid = $1)
            order by b.id
            """);
        Add("""
            select d.name, u.name from task t join task_executor e on e.task_id = t.id and e.released_at is null
            join device d on d.id = e.device_id left join app_user u on u.id = e.user_id where t.uuid = $1 order by e.id
            """);
        b.BatchCommands.Add(new NpgsqlBatchCommand("select key, scope, value::text from setting where scope like 'op:%'"));
        await using var r = await b.ExecuteReaderAsync(ct);
        if (!await r.ReadAsync(ct)) return null;
        var kind = r.GetString(2);
        var showPlanDefault = r.GetBoolean(10);
        var ownSettings = r.GetString(9);
        var head = (Uuid: r.GetGuid(0), Version: r.GetInt32(1), Number: r.GetString(3), Date: r.IsDBNull(4) ? (DateOnly?)null : r.GetFieldValue<DateOnly>(4),
            Warehouse: Str(r, 5), Counterparty: Str(r, 6), Status: r.GetString(7), Multi: r.GetBoolean(8));
        var rawLines = new List<(long Id, long Item, long? Variant, long? Package, decimal? Plan, decimal Fact, bool Removed, bool Added)>();
        await r.NextResultAsync(ct);
        while (await r.ReadAsync(ct))
            rawLines.Add((r.GetInt64(0), r.GetInt64(1), N(r, 2), N(r, 3), r.IsDBNull(4) ? null : r.GetDecimal(4), r.GetDecimal(5), r.GetBoolean(6), r.GetBoolean(7)));
        var items = new List<ItemOut>();
        await r.NextResultAsync(ct);
        while (await r.ReadAsync(ct)) items.Add(new ItemOut(r.GetInt64(0), r.GetString(1), Str(r, 2), r.GetString(3), Str(r, 4), r.GetBoolean(5), r.IsDBNull(6) ? null : r.GetBoolean(6)));
        var packages = new List<PackageOut>();
        await r.NextResultAsync(ct);
        while (await r.ReadAsync(ct)) packages.Add(new PackageOut(r.GetInt64(0), r.GetInt64(1), r.GetString(2), r.GetDecimal(3)));
        var barcodes = new List<BarcodeOut>();
        await r.NextResultAsync(ct);
        while (await r.ReadAsync(ct)) barcodes.Add(new BarcodeOut(r.GetInt64(0), r.GetString(1), r.GetInt64(2), N(r, 3)));
        var executors = new List<ExecutorOut>();
        await r.NextResultAsync(ct);
        while (await r.ReadAsync(ct)) executors.Add(new ExecutorOut(r.GetString(0), Str(r, 1)));
        var opRows = new List<(string, string, string)>();
        await r.NextResultAsync(ct);
        while (await r.ReadAsync(ct)) opRows.Add((r.GetString(0), r.GetString(1), r.GetString(2)));
        var ops = OpSettings.FromRows(opRows);
        var settings = Merge(DefaultSettings(kind, showPlanDefault, ops.TryGetValue(kind, out var op) ? op : OpSettings.Defaults(kind)), ownSettings);
        var showPlan = settings.TryGetProperty("show_plan", out var sp) && sp.ValueKind == JsonValueKind.True;
        var lines = rawLines.Select(l => new TaskLineOut(l.Id, l.Item, l.Variant, l.Package, showPlan ? l.Plan : null, l.Fact, l.Removed,
            l.Added ? true : null)).ToList();
        return new FullTask(head.Uuid, head.Version, kind, head.Number, head.Date, head.Warehouse, head.Counterparty, head.Status, head.Multi,
            settings, lines, items, packages, barcodes, executors);
    }

    private static JsonElement Merge(string defaults, string actual)
    {
        var d = JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(defaults)!;
        foreach (var (k, v) in JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(actual) ?? []) d[k] = v;
        return JsonSerializer.SerializeToElement(d);
    }

    private static async Task<(long Id, string Status, bool Multi)> LockAsync(NpgsqlConnection c, NpgsqlTransaction tx, Guid uuid, CancellationToken ct)
    {
        await using var q = new NpgsqlCommand("select id, status, multi_executor from task where uuid = $1 for update", c, tx);
        q.Parameters.Add(new NpgsqlParameter { Value = uuid });
        await using var r = await q.ExecuteReaderAsync(ct);
        if (!await r.ReadAsync(ct)) throw ApiException.NotFound("task");
        return (r.GetInt64(0), r.GetString(1), r.GetBoolean(2));
    }

    /// <summary>У задания один исполнитель, и это другой ТСД — task_taken.</summary>
    private static async Task ThrowIfTakenAsync(NpgsqlConnection c, NpgsqlTransaction tx, long task, long device, CancellationToken ct)
    {
        await using var q = new NpgsqlCommand("""
            select d.name, u.name from task_executor e join device d on d.id = e.device_id left join app_user u on u.id = e.user_id
            where e.task_id = $1 and e.released_at is null and e.device_id <> $2 limit 1
            """, c, tx);
        q.Parameters.Add(new NpgsqlParameter { Value = task });
        q.Parameters.Add(new NpgsqlParameter { Value = device });
        await using var r = await q.ExecuteReaderAsync(ct);
        if (await r.ReadAsync(ct))
            throw new ApiException(409, "task_taken", "err.task_taken",
                new Dictionary<string, string> { ["device"] = r.GetString(0), ["by"] = Str(r, 1) ?? "" });
    }

    /// <summary>Снять задание со всех ТСД из панели (ТСД сломан или потерян): его сможет взять другой.</summary>
    public static async Task ReleaseAllAsync(NpgsqlDataSource ds, long id, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        await using (var l = new NpgsqlCommand("select 1 from task where id = $1 for update", c, tx))
        {
            l.Parameters.Add(new NpgsqlParameter { Value = id });
            await l.ExecuteScalarAsync(ct);
        }
        await using var cmd = new NpgsqlCommand("""
            with x as (update task_executor set released_at = now() where task_id = $1 and released_at is null returning device_id),
            t as (update task set status = 'paused' where id = $1 and status = 'in_progress' and exists (select 1 from x))
            insert into audit_log (actor, action, details)
            select 'panel', 'task.release', jsonb_build_object('task', $1::bigint, 'device', x.device_id) from x
            """, c, tx);
        cmd.Parameters.Add(new NpgsqlParameter { Value = id });
        await cmd.ExecuteNonQueryAsync(ct);
        await tx.CommitAsync(ct);
    }

    private static async Task SetStatusAsync(NpgsqlConnection c, NpgsqlTransaction tx, long id, string status, CancellationToken ct)
    {
        await using var u = new NpgsqlCommand("update task set status = $2 where id = $1 and status <> $2", c, tx);
        u.Parameters.Add(new NpgsqlParameter { Value = id });
        u.Parameters.Add(new NpgsqlParameter { Value = status });
        await u.ExecuteNonQueryAsync(ct);
    }

    private static ApiException ClosedError(string status) => status == "cancelled"
        ? new ApiException(409, "task_cancelled", "err.task_cancelled")
        : new ApiException(409, "task_closed", "err.task_closed", new Dictionary<string, string> { ["status"] = status });

    private static string? Str(NpgsqlDataReader r, int i) => r.IsDBNull(i) ? null : r.GetString(i);
    private static long? N(NpgsqlDataReader r, int i) => r.IsDBNull(i) ? null : r.GetInt64(i);
}
