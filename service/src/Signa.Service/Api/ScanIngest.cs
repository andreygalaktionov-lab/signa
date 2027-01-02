using System.Globalization;
using System.Text.Json;
using Npgsql;
using NpgsqlTypes;
using Signa.Exchange.Codes;

namespace Signa.Service.Api;

public sealed record ScanEventIn(
    Guid Uuid, long Seq, string? Kind, Guid? Task, long? Line, Guid? User, string? Raw, string? CodeType, decimal? Qty,
    string? T, Guid? UndoOf, long? Item, long? Package, string? Marking);

public sealed record ScanBatchIn(List<ScanEventIn>? Events);

public sealed record FactOut(Guid Task, long Line, long Item, long? Package, decimal Fact);

public sealed record TaskStateOut(Guid Uuid, int Version, string Status);

public sealed record RejectedOut(Guid Uuid, long Seq, string Code, string MessageKey, IReadOnlyDictionary<string, string>? Args = null);

public sealed record ScanBatchOut(
    long AcceptedToSeq, List<FactOut> Facts, List<TaskStateOut> Tasks, int? TaskVersion, List<RejectedOut> Rejected, List<Guid> WithoutItem);

/// <summary>
/// Приём пачки сканов (contracts/tsd-api-v1.md «Сканы», правила — ADR-0007). Одна транзакция, постоянное число SQL-запросов
/// независимо от размера пачки (до 500 событий).
/// <list type="bullet">
/// <item>Идемпотентность: по uuid и по (device_id, device_seq). Повтор пачки даёт тот же ответ: отклонённые события тоже
/// сохраняются (столбец reject), поэтому причина отказа при повторе та же. Факты в ответе — текущие.</item>
/// <item>Товар и строку определяет служба по коду (фильтр этапа 2 + справочник), а не ТСД: package/line/marking
/// из события — только подсказка. item решает, лишь когда код подходит нескольким товарам: его выбрал кладовщик.</item>
/// <item>Код маркировки в задании принимается один раз среди неотменённых сканов (частичный уникальный индекс решает гонку
/// двух ТСД); повтор — reject marking_duplicate. Ключ пачки — GTIN + серийный номер (scan_event.marking_key), а не
/// строка кода: та же пачка с GS и без, с ведущим GS — один ключ; raw хранится как пришёл.</item>
/// <item>Штрихкод не из справочника — скан принят без товара и попадает в «Штрихкоды без товара».</item>
/// <item>Факт строки = последняя действующая правка (set_qty/reset_line) + действующие сканы после неё, по порядку прихода.</item>
/// <item>Отгрузка (ADR-0013): больше плана не принимается, если перебор запрещён (over_forbidden); если задание уже у
/// другого ТСД — task_taken. Такие задания блокируются на время пачки, поэтому предел точный.</item>
/// </list>
/// </summary>
public static class ScanIngest
{
    public const int MaxBatch = 500;
    private const int AdvisoryClass = 7001; // pg_advisory_xact_lock(класс, task_id): создание строк задания

    private static readonly string[] Kinds = ["scan", "set_qty", "reset_line", "undo"];
    private static readonly string[] Closed = ["finished", "sending", "done", "error", "cancelled"];

    private sealed record TaskInfo(long Id, Guid Uuid, string Kind, string Status, int Version)
    {
        public bool IsClosed => Closed.Contains(Status);
        public bool HasLines => Kind != "collect";
    }

    private sealed record LineInfo(long Id, long TaskId, long ItemId, long? PackageId, bool Removed, decimal? Plan, decimal Fact);

    /// <summary>Факт строки по ходу пачки: правка задаёт его заново, сканы после неё прибавляют (то же правило, что в пересчёте).</summary>
    private sealed class Running
    {
        private readonly List<(Guid Uuid, bool Edit, decimal Qty)> _events = [];
        public decimal Fact { get; private set; }

        public void Add(Guid uuid, bool edit, decimal qty)
        {
            _events.Add((uuid, edit, qty));
            Fact = edit ? qty : Fact + qty;
        }

        /// <summary>Каким станет факт без этого события.</summary>
        public decimal Without(Guid uuid)
        {
            decimal f = 0;
            foreach (var e in _events) if (e.Uuid != uuid) f = e.Edit ? e.Qty : f + e.Qty;
            return f;
        }

        public void Remove(Guid uuid)
        {
            Fact = Without(uuid);
            _events.RemoveAll(e => e.Uuid == uuid);
        }
    }

    private sealed record Target(Guid Uuid, long DeviceId, long? TaskId, long? LineId, string Kind, bool Undone, bool Rejected,
        decimal Qty, string Raw, string? CodeType, long? ItemId, long? PackageId);

    /// <summary>Строка scan_event к вставке.</summary>
    private sealed class Row
    {
        public required ScanEventIn In;
        public long? TaskId, LineId, UserId, ItemId, PackageId;
        public string Raw = "";
        public string? CodeType, Marking, MarkingKey;
        public decimal Qty;
        public DateTime? DeviceTime;
        public short? TzOffset;
        public bool Undone;
        public RejectedOut? Reject;
        public (long Task, long Item)? NeedLine;
        public (long? Task, string Value)? Unknown;
        public (long? Task, string Value)? UnknownUndo; // отмена скана без товара из прошлой пачки
        public Guid? DbUndoTarget;
    }

    public static async Task<ScanBatchOut> IngestAsync(NpgsqlDataSource ds, long deviceId, ScanBatchIn? batch, CancellationToken ct)
    {
        var events = batch?.Events;
        if (events == null || events.Count == 0) throw ApiException.Validation("events_empty", "events");
        if (events.Count > MaxBatch) throw ApiException.Validation("events_too_many", "events");
        var seen = new HashSet<Guid>();
        for (var i = 0; i < events.Count; i++)
        {
            var e = events[i];
            if (e.Uuid == Guid.Empty || !seen.Add(e.Uuid)) throw ApiException.Validation("uuid", $"events[{i}].uuid");
            if (e.Seq < 1 || (i > 0 && e.Seq <= events[i - 1].Seq)) throw ApiException.Validation("seq_order", $"events[{i}].seq");
            if (e.Kind == null || !Kinds.Contains(e.Kind)) throw ApiException.Validation("kind", $"events[{i}].kind");
        }

        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);

        // 1. Пачки одного устройства — по одной (повтор, пришедший параллельно с оригиналом, ждёт его).
        await using (var lockCmd = new NpgsqlCommand("select 1 from device where id = $1 for update", c, tx))
        {
            lockCmd.Parameters.Add(P(deviceId));
            await lockCmd.ExecuteScalarAsync(ct);
        }

        // 2. Что из пачки уже сохранено.
        var rejected = new List<RejectedOut>();
        var withoutItem = new List<Guid>();
        var factLines = new HashSet<long>();
        var taskIds = new HashSet<long>();
        var fresh = new List<ScanEventIn>();
        {
            var stored = new Dictionary<Guid, (long Device, long Seq, string? Reject, long? Task, long? Line, string Kind, long? Item)>();
            var storedSeq = new Dictionary<long, Guid>();
            await using var q = new NpgsqlCommand("""
                select e.uuid, e.device_id, e.device_seq, e.reject::text, e.task_id, e.line_id, e.kind, e.item_id
                from scan_event e where (e.device_id = $1 and e.device_seq = any($2)) or e.uuid = any($3)
                """, c, tx);
            q.Parameters.Add(P(deviceId));
            q.Parameters.Add(new NpgsqlParameter { Value = events.Select(e => e.Seq).ToArray() });
            q.Parameters.Add(new NpgsqlParameter { Value = events.Select(e => e.Uuid).ToArray() });
            await using (var r = await q.ExecuteReaderAsync(ct))
            {
                while (await r.ReadAsync(ct))
                {
                    var row = (r.GetInt64(1), r.GetInt64(2), r.IsDBNull(3) ? null : r.GetString(3), N64(r, 4), N64(r, 5), r.GetString(6), N64(r, 7));
                    stored[r.GetGuid(0)] = row;
                    if (row.Item1 == deviceId) storedSeq[row.Item2] = r.GetGuid(0);
                }
            }
            foreach (var e in events)
            {
                if (stored.TryGetValue(e.Uuid, out var s))
                {
                    if (s.Device != deviceId || s.Seq != e.Seq) { rejected.Add(Rej(e, "duplicate", "err.duplicate")); continue; }
                    if (s.Reject != null)
                    {
                        var err = JsonSerializer.Deserialize<ApiError>(s.Reject, ApiJson.Options)!;
                        rejected.Add(new RejectedOut(e.Uuid, e.Seq, err.Code, err.MessageKey, err.Args));
                    }
                    else if (s.Kind == "scan" && s.Item == null) withoutItem.Add(e.Uuid);
                    if (s.Line is { } l) factLines.Add(l);
                    if (s.Task is { } t) taskIds.Add(t);
                    continue;
                }
                if (storedSeq.ContainsKey(e.Seq)) { rejected.Add(Rej(e, "duplicate", "err.duplicate")); continue; }
                fresh.Add(e);
            }
        }

        if (fresh.Count > 0)
            await ProcessFreshAsync(c, tx, deviceId, fresh, rejected, withoutItem, factLines, taskIds, ct);

        // Факты строк и состояние заданий: блокировка строк по порядку id, затем пересчёт новым снимком — он видит
        // закоммиченные сканы других ТСД, вставленные до того, как мы дождались блокировки. Именно no key update:
        // вставка scan_event берёт key share на строку задания (внешний ключ), и for update с ним взаимно блокируется.
        var facts = new List<FactOut>();
        var tasks = new List<TaskStateOut>();
        await using (var b = new NpgsqlBatch(c, tx))
        {
            var lines = factLines.ToArray();
            b.BatchCommands.Add(Cmd("select id from task_line where id = any($1) order by id for no key update", lines));
            b.BatchCommands.Add(Cmd("""
                update task_line l set fact = f.fact
                from (select x.id, coalesce(b.qty, 0) + coalesce(s.sum, 0) as fact
                      from unnest($1::bigint[]) x(id)
                      left join lateral (select e.id, e.qty from scan_event e
                                         where e.line_id = x.id and e.kind in ('set_qty', 'reset_line') and not e.undone and e.reject is null
                                         order by e.id desc limit 1) b on true
                      left join lateral (select sum(e.qty) as sum from scan_event e
                                         where e.line_id = x.id and e.id > coalesce(b.id, 0)
                                           and e.kind = 'scan' and not e.undone and e.reject is null) s on true) f
                where l.id = f.id
                """, lines));
            b.BatchCommands.Add(Cmd("""
                select t.uuid, l.id, l.item_id, l.package_id, l.fact from task_line l join task t on t.id = l.task_id
                where l.id = any($1) order by l.id
                """, lines));
            b.BatchCommands.Add(Cmd("select uuid, version, status from task where id = any($1) order by id", taskIds.ToArray()));
            await using var r = await b.ExecuteReaderAsync(ct);
            await r.NextResultAsync(ct); // после блокировки; update набора строк не даёт — reader его пропускает
            while (await r.ReadAsync(ct)) facts.Add(new FactOut(r.GetGuid(0), r.GetInt64(1), r.GetInt64(2), N64(r, 3), r.GetDecimal(4)));
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct)) tasks.Add(new TaskStateOut(r.GetGuid(0), r.GetInt32(1), r.GetString(2)));
        }
        await tx.CommitAsync(ct);

        rejected.Sort((a, b) => a.Seq.CompareTo(b.Seq));
        return new ScanBatchOut(events[^1].Seq, facts, tasks, tasks.Count == 1 ? tasks[0].Version : null, rejected, withoutItem);
    }

    private static async Task ProcessFreshAsync(NpgsqlConnection c, NpgsqlTransaction tx, long deviceId, List<ScanEventIn> fresh,
        List<RejectedOut> rejected, List<Guid> withoutItem, HashSet<long> factLines, HashSet<long> taskIds, CancellationToken ct)
    {
        // Коды проверяются фильтром этапа 2 до запросов: в базу идут только канонические значения.
        var checks = new Dictionary<Guid, CodeCheck>();
        foreach (var e in fresh.Where(e => e.Kind == "scan" && e.Raw != null))
            checks[e.Uuid] = BarcodeValidator.Check(e.Raw, Sym(e.CodeType));

        var taskUuids = fresh.Where(e => e.Task != null).Select(e => e.Task!.Value).Distinct().ToArray();
        var userUuids = fresh.Where(e => e.User != null).Select(e => e.User!.Value).Distinct().ToArray();
        var values = checks.Values.Where(x => x.Ok).Select(x => x.Value!).Distinct().ToArray();
        var lineIds = fresh.Where(e => e.Kind is "set_qty" or "reset_line" && e.Line != null).Select(e => e.Line!.Value).Distinct().ToArray();
        // Правка строки, которой ТСД ещё не знает id (товар не из задания, добавленный на ТСД), — по товару.
        var editPairs = fresh.Where(e => e.Kind is "set_qty" or "reset_line" && e.Line == null && e.Task != null && e.Item != null)
            .Select(e => (Task: e.Task!.Value, Item: e.Item!.Value)).Distinct().ToList();
        var scanPairs = fresh.Where(e => e.Kind == "scan" && e.Task != null && checks.TryGetValue(e.Uuid, out var x) && x.Ok)
            .Select(e => (Task: e.Task!.Value, checks[e.Uuid].Value!)).Distinct().ToList();
        var markPairs = fresh.Where(e => e.Kind == "scan" && e.Task != null && checks.TryGetValue(e.Uuid, out var x) && x.Ok && x.MarkingKey != null)
            .Select(e => (Task: e.Task!.Value, checks[e.Uuid].MarkingKey!)).Distinct().ToList();
        var undoUuids = fresh.Where(e => e.Kind == "undo" && e.UndoOf != null).Select(e => e.UndoOf!.Value).Distinct().ToArray();

        var tasks = new Dictionary<Guid, TaskInfo>();
        var tasksById = new Dictionary<long, TaskInfo>();
        var users = new Dictionary<Guid, (long Id, string Role)>();
        var barcodes = new Dictionary<string, List<(long Item, long? Package, decimal Factor)>>();
        var lines = new Dictionary<long, LineInfo>();
        var held = new Dictionary<(long, string), string>();
        var targets = new Dictionary<Guid, Target>();
        var takenBy = new Dictionary<long, (string Device, string By)>();
        var running = new Dictionary<long, Running>();
        Dictionary<string, OpSettings> ops;
        OpSettings Op(TaskInfo t) => ops.TryGetValue(t.Kind, out var o) ? o : OpSettings.Defaults(t.Kind);

        // 3. Справочная информация к пачке — одним обращением к базе (NpgsqlBatch), каждый запрос по индексу.
        await using (var b = new NpgsqlBatch(c, tx))
        {
            // Отгрузка и приёмка: пачки одного задания — по одной, иначе два ТСД вместе превысили бы план.
            b.BatchCommands.Add(Cmd($"""
                select id from task where kind in {OpSettings.OneDeviceSql} and (uuid = any($1) or id in (select task_id from scan_event where uuid = any($2)))
                order by id for no key update
                """, taskUuids, undoUuids));
            b.BatchCommands.Add(Cmd("select id, uuid, kind, status, version from task where uuid = any($1) for key share", taskUuids));
            b.BatchCommands.Add(Cmd("select id, uuid, role from app_user where uuid = any($1) and active and not deleted", userUuids));
            b.BatchCommands.Add(Cmd("""
                select b.value, b.item_id, b.package_id, coalesce(p.factor, 1)
                from barcode b join item i on i.id = b.item_id and not i.deleted left join package p on p.id = b.package_id
                where b.value = any($1) and not b.deleted
                order by b.item_id
                """, values));
            b.BatchCommands.Add(Cmd("""
                select l.id, l.task_id, l.item_id, l.package_id, l.removed, l.plan, l.fact from task_line l where l.id = any($1)
                union
                select l.id, l.task_id, l.item_id, l.package_id, l.removed, l.plan, l.fact
                from scan_event e join task_line l on l.id = e.line_id where e.uuid = any($6)
                union
                select l.id, l.task_id, l.item_id, l.package_id, l.removed, l.plan, l.fact
                from unnest($2::uuid[], $3::text[]) u(tu, v)
                join task t on t.uuid = u.tu
                join barcode b on b.value = u.v and not b.deleted
                join task_line l on l.task_id = t.id and l.item_id = b.item_id and l.variant_id is null
                union
                select l.id, l.task_id, l.item_id, l.package_id, l.removed, l.plan, l.fact
                from unnest($4::uuid[], $5::bigint[]) u(tu, i)
                join task t on t.uuid = u.tu
                join task_line l on l.task_id = t.id and l.item_id = u.i and l.variant_id is null
                """, lineIds, scanPairs.Select(p => p.Task).ToArray(), scanPairs.Select(p => p.Item2).ToArray(),
                editPairs.Select(p => p.Task).ToArray(), editPairs.Select(p => p.Item).ToArray(), undoUuids));
            b.BatchCommands.Add(Cmd("""
                select e.task_id, e.marking_key, d.name
                from unnest($1::uuid[], $2::text[]) u(tu, m)
                join task t on t.uuid = u.tu
                join scan_event e on e.task_id = t.id and e.marking_key = u.m and e.kind = 'scan' and not e.undone and e.reject is null
                join device d on d.id = e.device_id
                """, markPairs.Select(p => p.Task).ToArray(), markPairs.Select(p => p.Item2).ToArray()));
            b.BatchCommands.Add(Cmd("""
                select e.uuid, e.device_id, e.task_id, e.line_id, e.kind, e.undone, e.reject is not null, e.qty, e.raw, e.code_type,
                       e.item_id, e.package_id, t.uuid, t.kind, t.status, t.version
                from scan_event e left join task t on t.id = e.task_id
                where e.uuid = any($1)
                """, undoUuids));
            b.BatchCommands.Add(new NpgsqlBatchCommand("select key, scope, value::text from setting where scope like 'op:%'"));
            b.BatchCommands.Add(CmdP($"""
                select e.task_id, d.name, coalesce(u.name, '') from task t join task_executor e on e.task_id = t.id and e.released_at is null
                join device d on d.id = e.device_id left join app_user u on u.id = e.user_id
                where t.uuid = any($1) and t.kind in {OpSettings.OneDeviceSql} and e.device_id <> $2
                """, [new NpgsqlParameter { Value = taskUuids }, P(deviceId)]));
            // Отмена правки возвращает прежний факт: чтобы его узнать, нужны действующие события строки.
            b.BatchCommands.Add(Cmd($"""
                select e.line_id, e.uuid, e.kind <> 'scan', e.qty from scan_event e join task t on t.id = e.task_id
                where t.kind in {OpSettings.OneDeviceSql} and e.line_id in (select line_id from scan_event where uuid = any($1))
                  and e.kind <> 'undo' and not e.undone and e.reject is null
                order by e.id
                """, undoUuids));
            await using var r = await b.ExecuteReaderAsync(ct);
            await r.NextResultAsync(ct); // после блокировки заданий отгрузки
            while (await r.ReadAsync(ct))
            {
                var t = new TaskInfo(r.GetInt64(0), r.GetGuid(1), r.GetString(2), r.GetString(3), r.GetInt32(4));
                tasks[t.Uuid] = t;
                tasksById[t.Id] = t;
            }
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct)) users[r.GetGuid(1)] = (r.GetInt64(0), r.GetString(2));
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct))
            {
                if (!barcodes.TryGetValue(r.GetString(0), out var owners)) barcodes[r.GetString(0)] = owners = [];
                owners.Add((r.GetInt64(1), N64(r, 2), r.GetDecimal(3)));
            }
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct)) lines[r.GetInt64(0)] = new LineInfo(r.GetInt64(0), r.GetInt64(1), r.GetInt64(2), N64(r, 3), r.GetBoolean(4),
                r.IsDBNull(5) ? null : r.GetDecimal(5), r.GetDecimal(6));
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct)) held[(r.GetInt64(0), r.GetString(1))] = r.GetString(2);
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct))
            {
                targets[r.GetGuid(0)] = new Target(r.GetGuid(0), r.GetInt64(1), N64(r, 2), N64(r, 3), r.GetString(4), r.GetBoolean(5),
                    r.GetBoolean(6), r.GetDecimal(7), r.GetString(8), r.IsDBNull(9) ? null : r.GetString(9), N64(r, 10), N64(r, 11));
                if (!r.IsDBNull(12) && !tasksById.ContainsKey(r.GetInt64(2)))
                {
                    var t = new TaskInfo(r.GetInt64(2), r.GetGuid(12), r.GetString(13), r.GetString(14), r.GetInt32(15));
                    tasks[t.Uuid] = t;
                    tasksById[t.Id] = t;
                }
            }
            await r.NextResultAsync(ct);
            var opRows = new List<(string, string, string)>();
            while (await r.ReadAsync(ct)) opRows.Add((r.GetString(0), r.GetString(1), r.GetString(2)));
            ops = OpSettings.FromRows(opRows);
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct)) takenBy[r.GetInt64(0)] = (r.GetString(1), r.GetString(2));
            await r.NextResultAsync(ct);
            while (await r.ReadAsync(ct))
            {
                if (!running.TryGetValue(r.GetInt64(0), out var run)) running[r.GetInt64(0)] = run = new Running();
                run.Add(r.GetGuid(1), r.GetBoolean(2), r.GetDecimal(3));
            }
        }

        Running Run(LineInfo l)
        {
            if (running.TryGetValue(l.Id, out var x)) return x;
            running[l.Id] = x = new Running();
            x.Add(Guid.Empty, true, l.Fact);
            return x;
        }

        // Перебор запрещён: событие не должно поднять факт строки выше плана (уменьшить уже лишнее — можно).
        bool Over(TaskInfo t, LineInfo l, decimal next) =>
            OpSettings.OneDevice(t.Kind) && Op(t).Over == "forbid" && next > Run(l).Fact
            // Строка не из документа (добавлена сканом или убрана в 1С): её разрешает другая настройка — «Товар не из задания».
            && (l.Removed || l.Plan == null ? Op(t).Foreign == "forbid" && next > 0 : next > l.Plan);

        // Строки задания по (задание, товар, упаковка) без удалённых из документа.
        var byKey = lines.Values.Where(l => !l.Removed).GroupBy(l => (l.TaskId, l.ItemId, l.PackageId)).ToDictionary(g => g.Key, g => g.First());

        // 4. Разбор событий по порядку seq.
        var rows = new List<Row>(fresh.Count);
        var inBatch = new Dictionary<Guid, Row>();
        var batchMarks = new HashSet<(long, string)>();
        foreach (var e in fresh)
        {
            var row = new Row { In = e, Raw = e.Raw ?? "", CodeType = Cut(e.CodeType, 32) };
            rows.Add(row);
            (row.DeviceTime, row.TzOffset) = ParseTime(e.T);
            if (e.User is { } uu && users.TryGetValue(uu, out var user)) row.UserId = user.Id;
            TaskInfo? task = null;
            if (e.Task is { } tu)
            {
                if (!tasks.TryGetValue(tu, out task)) { row.Reject = Rej(e, "not_found", "err.not_found", ("what", "task")); continue; }
                row.TaskId = task.Id;
                if (!task.IsClosed && takenBy.TryGetValue(task.Id, out var other))
                {
                    row.Reject = Rej(e, "task_taken", "err.task_taken", ("device", other.Device), ("by", other.By));
                    continue;
                }
            }

            switch (e.Kind)
            {
                case "scan":
                {
                    if (e.Raw == null) { row.Reject = Rej(e, "validation", "err.validation", ("what", "raw")); break; }
                    if (task is { IsClosed: true }) { row.Reject = Closed_(e, task); break; }
                    var check = checks[e.Uuid];
                    if (!check.Ok) { row.Reject = Rej(e, "validation", check.Reason!); break; }
                    var qty = e.Qty ?? 1;
                    if (check.MarkingCode != null) qty = 1; // код маркировки — одна пачка
                    if (qty <= 0 || qty > 1_000_000_000m || decimal.Round(qty, 3) != qty)
                    {
                        row.Reject = Rej(e, "validation", "err.validation", ("what", "qty"));
                        break;
                    }
                    row.Marking = check.MarkingCode;
                    row.MarkingKey = check.MarkingKey;
                    if (row.MarkingKey != null && task != null)
                    {
                        if (held.TryGetValue((task.Id, row.MarkingKey), out var by) || batchMarks.Contains((task.Id, row.MarkingKey)))
                        {
                            row.Reject = Rej(e, "marking_duplicate", "err.marking_duplicate", ("device", by ?? ""));
                            break;
                        }
                        batchMarks.Add((task.Id, row.MarkingKey));
                    }
                    if (Owner(barcodes.GetValueOrDefault(check.Value!), e.Item) is { } bc)
                    {
                        row.ItemId = bc.Item;
                        row.PackageId = bc.Package;
                        row.Qty = qty;
                        if (task is { HasLines: true })
                        {
                            // Строка с той же упаковкой; иначе строка в базовых единицах (кол-во × коэффициент); иначе новая строка
                            // в базовых единицах — «товар не из задания» (инвентаризация).
                            if (byKey.TryGetValue((task.Id, bc.Item, bc.Package), out var same)) row.LineId = same.Id;
                            else
                            {
                                row.Qty = qty * bc.Factor;
                                if (byKey.TryGetValue((task.Id, bc.Item, null), out var unit)) row.LineId = unit.Id;
                                else if (Op(task).Foreign == "forbid")
                                {
                                    // Настройка операции «Товар не из задания: запретить» (ТСД при ней скан не считает).
                                    row.Reject = Rej(e, "foreign_forbidden", "err.foreign_forbidden");
                                    break;
                                }
                                else row.NeedLine = (task.Id, bc.Item);
                            }
                            if (row.LineId is { } sl && OpSettings.OneDevice(task.Kind))
                            {
                                if (Over(task, lines[sl], Run(lines[sl]).Fact + row.Qty))
                                {
                                    if (row.MarkingKey != null) batchMarks.Remove((task.Id, row.MarkingKey));
                                    row.Reject = Rej(e, "over_forbidden", "err.over_forbidden");
                                    break;
                                }
                                Run(lines[sl]).Add(e.Uuid, false, row.Qty);
                            }
                        }
                    }
                    else
                    {
                        row.Qty = qty;
                        // «Сбор ШК» и сканы вне задания — общий список «без товара» (Штрихкоды.xlsx), иначе — список задания.
                        row.Unknown = (task is { HasLines: true } ? task.Id : null, check.Value!);
                    }
                    break;
                }
                case "set_qty":
                case "reset_line":
                {
                    if (task == null) { row.Reject = Rej(e, "validation", "err.validation", ("what", "task")); break; }
                    if (task.IsClosed) { row.Reject = Closed_(e, task); break; }
                    // Строка — по id; без id — по товару (строка в базовых единицах; нет её — новая строка «не из задания»).
                    LineInfo? line = null;
                    if (e.Line is { } lid)
                    {
                        if (!lines.TryGetValue(lid, out line) || line.TaskId != task.Id) line = null;
                    }
                    else if (e.Item is { } eit && task.HasLines)
                    {
                        if (byKey.TryGetValue((task.Id, eit, null), out var byItem)) line = byItem;
                        else if (Op(task).Foreign == "forbid") { row.Reject = Rej(e, "foreign_forbidden", "err.foreign_forbidden"); break; }
                        else row.NeedLine = (task.Id, eit);
                    }
                    if (line == null && row.NeedLine == null)
                    {
                        row.Reject = Rej(e, "not_found", "err.not_found", ("what", "line"));
                        break;
                    }
                    if (e.Kind == "reset_line")
                    {
                        // Обнулить строку может любой пользователь (решение владельца, этап 4b); кто и с какого ТСД —
                        // в scan_event (user_id, device_id, время) и в истории задания в панели.
                        row.Qty = 0;
                    }
                    else
                    {
                        // «Ручная правка количества»: запрещена / все (настройка операции, по умолчанию все; ADR-0009).
                        if (!OpSettings.CanSetQty(Op(task).ManualQty))
                        {
                            row.Reject = Rej(e, "forbidden", "err.manual_qty_forbidden");
                            break;
                        }
                        if (e.Qty is not { } q || q < 0 || q > 1_000_000_000m || decimal.Round(q, 3) != q)
                        {
                            row.Reject = Rej(e, "validation", "err.validation", ("what", "qty"));
                            break;
                        }
                        row.Qty = q;
                    }
                    if (line != null)
                    {
                        if (Over(task, line, row.Qty)) { row.Reject = Rej(e, "over_forbidden", "err.over_forbidden"); break; }
                        if (OpSettings.OneDevice(task.Kind)) Run(line).Add(e.Uuid, true, row.Qty);
                        row.LineId = line.Id;
                        row.ItemId = line.ItemId;
                        row.PackageId = line.PackageId;
                    }
                    else row.ItemId = e.Item;
                    break;
                }
                case "undo":
                {
                    if (e.UndoOf is not { } target) { row.Reject = Rej(e, "validation", "err.validation", ("what", "undo_of")); break; }
                    Target? t = null;
                    if (inBatch.TryGetValue(target, out var br))
                        t = new Target(target, deviceId, br.TaskId, br.LineId, br.In.Kind!, br.Undone, false, br.Qty, br.Raw, br.CodeType, br.ItemId, br.PackageId);
                    else if (targets.TryGetValue(target, out var dt)) t = dt;
                    if (t == null) { row.Reject = Rej(e, "undo_not_found", "err.undo_not_found"); break; }
                    if (t.DeviceId != deviceId) { row.Reject = Rej(e, "undo_foreign", "err.undo_foreign"); break; }
                    if (t.Kind == "undo" || t.Rejected) { row.Reject = Rej(e, "undo_invalid", "err.undo_invalid"); break; }
                    if (t.Undone || rows.Any(x => x.DbUndoTarget == target && x.Reject == null))
                    {
                        row.Reject = Rej(e, "undo_already", "err.undo_already");
                        break;
                    }
                    if (t.TaskId is { } ttid && tasksById.TryGetValue(ttid, out var tt) && tt.IsClosed) { row.Reject = Closed_(e, tt); break; }
                    if (t.LineId is { } ul && lines.TryGetValue(ul, out var undoLine) && tasksById.TryGetValue(undoLine.TaskId, out var ut) && OpSettings.OneDevice(ut.Kind))
                    {
                        if (Over(ut, undoLine, Run(undoLine).Without(target))) { row.Reject = Rej(e, "over_forbidden", "err.over_forbidden"); break; }
                        Run(undoLine).Remove(target);
                    }
                    row.TaskId = t.TaskId;
                    row.LineId = t.LineId;
                    row.ItemId = t.ItemId;
                    row.PackageId = t.PackageId;
                    row.Qty = t.Qty;
                    row.Raw = t.Raw;
                    row.CodeType = t.CodeType;
                    if (br != null)
                    {
                        br.Undone = true;
                        if (br.Unknown != null) br.Unknown = null; // отменённый скан без товара не попадает в список
                    }
                    else
                    {
                        row.DbUndoTarget = target;
                        if (t.Kind == "scan" && t.ItemId == null && t.LineId == null)
                        {
                            var v = BarcodeValidator.Check(t.Raw, Sym(t.CodeType));
                            if (v.Ok)
                            {
                                var hasLines = t.TaskId is { } x && tasksById.TryGetValue(x, out var ti) && ti.HasLines;
                                row.UnknownUndo = (hasLines ? t.TaskId : null, v.Value!);
                            }
                        }
                    }
                    break;
                }
            }
            if (row.Reject == null) inBatch[e.Uuid] = row;
        }

        // 5. Новые строки заданий («товар не из задания»): номер строки — под advisory-блокировкой задания.
        var need = rows.Where(r => r.Reject == null && r.NeedLine != null).Select(r => r.NeedLine!.Value).Distinct().ToList();
        if (need.Count > 0)
        {
            var nt = need.Select(n => n.Task).ToArray();
            var ni = need.Select(n => n.Item).ToArray();
            await using var b = new NpgsqlBatch(c, tx);
            b.BatchCommands.Add(Cmd($"select pg_advisory_xact_lock({AdvisoryClass}, t::int) from (select distinct t from unnest($1::bigint[]) t order by t) x", nt.Distinct().ToArray()));
            b.BatchCommands.Add(Cmd("""
                insert into task_line (task_id, line_no, item_id, plan, fact)
                select u.t, coalesce((select max(l.line_no) from task_line l where l.task_id = u.t), 0)
                            + row_number() over (partition by u.t order by u.i), u.i, null, 0
                from (select distinct t, i from unnest($1::bigint[], $2::bigint[]) x(t, i)) u
                on conflict do nothing
                """, nt, ni));
            b.BatchCommands.Add(Cmd("""
                select l.id, l.task_id, l.item_id from task_line l join unnest($1::bigint[], $2::bigint[]) u(t, i)
                    on l.task_id = u.t and l.item_id = u.i and l.variant_id is null and l.package_id is null
                """, nt, ni));
            var created = new Dictionary<(long, long), long>();
            await using (var r = await b.ExecuteReaderAsync(ct))
            {
                await r.NextResultAsync(ct); // после advisory-блокировок; insert набора строк не даёт
                while (await r.ReadAsync(ct)) created[(r.GetInt64(1), r.GetInt64(2))] = r.GetInt64(0);
            }
            foreach (var row in rows.Where(r => r.Reject == null && r.NeedLine != null)) row.LineId = created[row.NeedLine!.Value];
        }

        // 6. Вставка всех новых событий (и принятых, и отклонённых) одним запросом.
        var inserted = await InsertAsync(c, tx, deviceId, rows, ct);
        // Не вставились — гонка с другим ТСД: тот же код маркировки (сохраняем как отклонённый) или чужой uuid.
        var raced = rows.Where(r => !inserted.Contains(r.In.Uuid)).ToList();
        if (raced.Count > 0)
        {
            foreach (var r in raced)
            {
                if (r.Reject == null && r.MarkingKey != null)
                {
                    r.Reject = Rej(r.In, "marking_duplicate", "err.marking_duplicate", ("device", ""));
                    r.LineId = null;
                    r.Unknown = null;
                }
                else
                {
                    rejected.Add(Rej(r.In, "duplicate", "err.duplicate"));
                    r.Reject = null;
                    r.Unknown = null;
                    r.LineId = null;
                    r.DbUndoTarget = null;
                    r.TaskId = null;
                }
            }
            var again = raced.Where(r => r.Reject != null).ToList();
            if (again.Count > 0) await InsertAsync(c, tx, deviceId, again, ct);
            rows.RemoveAll(r => raced.Contains(r) && r.Reject == null);
        }

        // 7. Отмена сканов из прошлых пачек.
        var dbUndone = rows.Where(r => r.Reject == null && r.DbUndoTarget != null).Select(r => r.DbUndoTarget!.Value).ToArray();
        if (dbUndone.Length > 0)
        {
            await using var u = new NpgsqlCommand("update scan_event set undone = true where uuid = any($1) and device_id = $2 and not undone", c, tx);
            u.Parameters.Add(new NpgsqlParameter { Value = dbUndone });
            u.Parameters.Add(P(deviceId));
            await u.ExecuteNonQueryAsync(ct);
        }

        // 8. «Штрихкоды без товара»: счётчик по (задание, код).
        var unknown = rows.Where(r => r.Reject == null && r.Unknown != null && !r.Undone)
            .GroupBy(r => r.Unknown!.Value)
            .Select(g => (g.Key.Task, g.Key.Value, Count: g.Count(), g.First().CodeType, g.First().UserId)).ToList();
        if (unknown.Count > 0)
        {
            await using var u = new NpgsqlCommand("""
                insert into unknown_barcode (task_id, value, code_type, scan_count, first_user_id, first_device_id)
                select u.t, u.v, u.ct, u.n, u.usr, $6 from unnest($1::bigint[], $2::text[], $3::text[], $4::int[], $5::bigint[]) u(t, v, ct, n, usr)
                on conflict (task_id, value) do update set scan_count = unknown_barcode.scan_count + excluded.scan_count, last_at = now()
                """, c, tx);
            u.Parameters.Add(Arr(unknown.Select(x => x.Task).ToArray(), NpgsqlDbType.Bigint));
            u.Parameters.Add(Arr(unknown.Select(x => x.Value).ToArray(), NpgsqlDbType.Text));
            u.Parameters.Add(Arr(unknown.Select(x => x.CodeType).ToArray(), NpgsqlDbType.Text));
            u.Parameters.Add(Arr(unknown.Select(x => x.Count).ToArray(), NpgsqlDbType.Integer));
            u.Parameters.Add(Arr(unknown.Select(x => x.UserId).ToArray(), NpgsqlDbType.Bigint));
            u.Parameters.Add(P(deviceId));
            await u.ExecuteNonQueryAsync(ct);
        }
        var unknownUndo = rows.Where(r => r.Reject == null && r.UnknownUndo != null).GroupBy(r => r.UnknownUndo!.Value)
            .Select(g => (g.Key.Task, g.Key.Value, Count: g.Count())).ToList();
        if (unknownUndo.Count > 0)
        {
            await using var b = new NpgsqlBatch(c, tx);
            var p = new object[]
            {
                Arr(unknownUndo.Select(x => x.Task).ToArray(), NpgsqlDbType.Bigint), Arr(unknownUndo.Select(x => x.Value).ToArray(), NpgsqlDbType.Text),
                Arr(unknownUndo.Select(x => x.Count).ToArray(), NpgsqlDbType.Integer),
            };
            b.BatchCommands.Add(CmdP("""
                delete from unknown_barcode u using unnest($1::bigint[], $2::text[], $3::int[]) d(t, v, n)
                where u.task_id is not distinct from d.t and u.value = d.v and u.scan_count <= d.n and u.item_id is null
                """, p));
            b.BatchCommands.Add(CmdP("""
                update unknown_barcode u set scan_count = u.scan_count - d.n from unnest($1::bigint[], $2::text[], $3::int[]) d(t, v, n)
                where u.task_id is not distinct from d.t and u.value = d.v and u.scan_count > d.n
                """, p));
            await b.ExecuteNonQueryAsync(ct);
        }

        foreach (var r in rows)
        {
            if (r.Reject != null) rejected.Add(r.Reject);
            else
            {
                if (r.In.Kind == "scan" && r.ItemId == null) withoutItem.Add(r.In.Uuid);
                if (r.LineId is { } l) factLines.Add(l);
            }
            if (r.TaskId is { } t) taskIds.Add(t);
        }
    }

    /// <summary>
    /// Товар по коду. Владельцев несколько — тот, которого выбрал кладовщик; выбора нет или он устарел — null: скан уходит
    /// в «Без товара», где его видно, а не засчитывается наугад.
    /// </summary>
    private static (long Item, long? Package, decimal Factor)? Owner(List<(long Item, long? Package, decimal Factor)>? owners, long? chosen)
    {
        if (owners == null) return null;
        if (owners.Count == 1) return owners[0];
        foreach (var o in owners) if (o.Item == chosen) return o;
        return null;
    }

    private static async Task<HashSet<Guid>> InsertAsync(NpgsqlConnection c, NpgsqlTransaction tx, long deviceId, List<Row> rows, CancellationToken ct)
    {
        await using var cmd = new NpgsqlCommand("""
            insert into scan_event (uuid, device_id, device_seq, task_id, line_id, user_id, raw, code_type, item_id, package_id, qty,
                                    marking_code, kind, device_time, device_tz_offset, undo_of, undone, reject, marking_key)
            select u.uuid, $1, u.seq, u.task, u.line, u.usr, u.raw, u.ct, u.item, u.pkg, u.qty, u.mark, u.kind, u.t, u.tz, u.undo, u.undone, u.rej, u.mkey
            from unnest($2::uuid[], $3::bigint[], $4::bigint[], $5::bigint[], $6::bigint[], $7::text[], $8::text[], $9::bigint[],
                        $10::bigint[], $11::numeric[], $12::text[], $13::text[], $14::timestamptz[], $15::smallint[], $16::uuid[],
                        $17::boolean[], $18::jsonb[], $19::text[])
                 u(uuid, seq, task, line, usr, raw, ct, item, pkg, qty, mark, kind, t, tz, undo, undone, rej, mkey)
            on conflict do nothing
            returning uuid
            """, c, tx);
        cmd.Parameters.Add(P(deviceId));
        cmd.Parameters.Add(new NpgsqlParameter { Value = rows.Select(r => r.In.Uuid).ToArray() });
        cmd.Parameters.Add(new NpgsqlParameter { Value = rows.Select(r => r.In.Seq).ToArray() });
        cmd.Parameters.Add(Arr(rows.Select(r => r.TaskId).ToArray(), NpgsqlDbType.Bigint));
        cmd.Parameters.Add(Arr(rows.Select(r => r.Reject == null ? r.LineId : null).ToArray(), NpgsqlDbType.Bigint));
        cmd.Parameters.Add(Arr(rows.Select(r => r.UserId).ToArray(), NpgsqlDbType.Bigint));
        cmd.Parameters.Add(Arr(rows.Select(r => Cut(r.Raw, 4000)).ToArray(), NpgsqlDbType.Text));
        cmd.Parameters.Add(Arr(rows.Select(r => r.CodeType).ToArray(), NpgsqlDbType.Text));
        cmd.Parameters.Add(Arr(rows.Select(r => r.ItemId).ToArray(), NpgsqlDbType.Bigint));
        cmd.Parameters.Add(Arr(rows.Select(r => r.PackageId).ToArray(), NpgsqlDbType.Bigint));
        cmd.Parameters.Add(Arr(rows.Select(r => (decimal?)(r.Reject == null ? r.Qty : r.In.Qty is { } q && Math.Abs(q) < 1e12m ? decimal.Round(q, 3) : 0)).ToArray(), NpgsqlDbType.Numeric));
        cmd.Parameters.Add(Arr(rows.Select(r => r.Reject == null ? r.Marking : null).ToArray(), NpgsqlDbType.Text));
        cmd.Parameters.Add(Arr(rows.Select(r => r.In.Kind).ToArray(), NpgsqlDbType.Text));
        cmd.Parameters.Add(Arr(rows.Select(r => r.DeviceTime).ToArray(), NpgsqlDbType.TimestampTz));
        cmd.Parameters.Add(Arr(rows.Select(r => r.TzOffset).ToArray(), NpgsqlDbType.Smallint));
        cmd.Parameters.Add(Arr(rows.Select(r => r.In.Kind == "undo" ? r.In.UndoOf : null).ToArray(), NpgsqlDbType.Uuid));
        cmd.Parameters.Add(new NpgsqlParameter { Value = rows.Select(r => r.Undone).ToArray() });
        cmd.Parameters.Add(Arr(rows.Select(r => r.Reject == null ? null
            : JsonSerializer.Serialize(new ApiError(r.Reject.Code, r.Reject.MessageKey, r.Reject.Args), ApiJson.Options)).ToArray(), NpgsqlDbType.Jsonb));
        cmd.Parameters.Add(Arr(rows.Select(r => r.Reject == null ? r.MarkingKey : null).ToArray(), NpgsqlDbType.Text));
        var ok = new HashSet<Guid>();
        await using var r = await cmd.ExecuteReaderAsync(ct);
        while (await r.ReadAsync(ct)) ok.Add(r.GetGuid(0));
        return ok;
    }

    /// <summary>Время события ТСД: ISO 8601; момент хранится в UTC, смещение часов ТСД — отдельно. Без смещения — считается UTC.</summary>
    internal static (DateTime?, short?) ParseTime(string? t)
    {
        if (string.IsNullOrWhiteSpace(t)) return (null, null);
        if (!DateTimeOffset.TryParse(t, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var dto)) return (null, null);
        return (dto.UtcDateTime, (short)dto.Offset.TotalMinutes);
    }

    internal static Symbology Sym(string? codeType) => Symbologies.Parse(codeType);

    private static RejectedOut Closed_(ScanEventIn e, TaskInfo t) =>
        Rej(e, t.Status == "cancelled" ? "task_cancelled" : "task_closed", t.Status == "cancelled" ? "err.task_cancelled" : "err.task_closed",
            ("status", t.Status));

    private static RejectedOut Rej(ScanEventIn e, string code, string key, params (string K, string V)[] args) =>
        new(e.Uuid, e.Seq, code, key, args.Length == 0 ? null : args.ToDictionary(a => a.K, a => a.V));

    private static string? Cut(string? s, int max) => s == null ? null : s.Length > max ? s[..max] : s;

    private static long? N64(NpgsqlDataReader r, int i) => r.IsDBNull(i) ? null : r.GetInt64(i);

    private static NpgsqlParameter P(long v) => new() { Value = v };

    private static NpgsqlParameter Arr<T>(T[] values, NpgsqlDbType type) => new() { Value = values, NpgsqlDbType = NpgsqlDbType.Array | type };

    /// <summary>Каждый аргумент — массив (один параметр); params Array[], а не object[]: string[] не должен разворачиваться.</summary>
    private static NpgsqlBatchCommand Cmd(string sql, params Array[] args)
    {
        var cmd = new NpgsqlBatchCommand(sql);
        foreach (var a in args) cmd.Parameters.Add(new NpgsqlParameter { Value = a });
        return cmd;
    }

    private static NpgsqlBatchCommand CmdP(string sql, object[] args)
    {
        var cmd = new NpgsqlBatchCommand(sql);
        foreach (NpgsqlParameter a in args) cmd.Parameters.Add(a.Clone());
        return cmd;
    }
}
