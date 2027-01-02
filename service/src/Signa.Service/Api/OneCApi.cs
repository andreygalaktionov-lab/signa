using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using Npgsql;
using NpgsqlTypes;
using Signa.Exchange.Codes;
using Signa.Service.Panel;
using Signa.Service.Security;

namespace Signa.Service.Api;

public sealed record OneCHello(string? Config, string? ConfigVersion, string? ExtensionVersion);
public sealed record OneCWarehouse(string? Ref, string? Name, bool Deleted);
public sealed record OneCUser(string? Ref, string? Name, string? Pin, string? Lang, bool? Active);
public sealed record OneCPackage(string? Ref, string? Name, decimal Factor);
public sealed record OneCBarcode(string? Value, string? Package);
/// <param name="Packages">Полный список упаковок товара; null — не передан, не меняется. Так же <paramref name="Barcodes"/>.</param>
public sealed record OneCItem(string? Ref, string? Code, string? Article, string? Name, string? Unit, bool? Measured, bool Marking, bool Deleted,
    List<OneCPackage>? Packages, List<OneCBarcode>? Barcodes);
public sealed record OneCCatalog(List<OneCWarehouse>? Warehouses, List<OneCUser>? Users, List<OneCItem>? Items);
public sealed record OneCApplied(int Warehouses, int Users, int Items);
public sealed record OneCError(string Kind, string? Ref, string Code, string? Value = null);
public sealed record OneCCatalogReply(OneCApplied Applied, List<OneCError> Errors);

public sealed record OneCTaskLine(string? Item, decimal? Plan);
public sealed record OneCTask(string? Ref, string? Kind, string? Number, DateOnly? Date, string? Warehouse, string? Counterparty,
    bool? ShowPlan, bool? Multi, bool Cancelled, List<OneCTaskLine>? Lines);
public sealed record OneCTasks(List<OneCTask>? Tasks);
public sealed record OneCTaskReply(string? Ref, string Result, string? Status = null, int? Version = null, string? Code = null, string? Value = null);

public sealed record OneCResultLine(string? Item, string? Code, string? Name, decimal? Plan, decimal Fact);
public sealed record OneCUnknown(string Value, int Count);
public sealed record OneCResult(Guid Uuid, string Task, string Kind, string Number, DateTimeOffset? FinishedAt, List<string> Users,
    List<OneCResultLine> Lines, List<OneCUnknown> Unknown, string? Comment = null);
public sealed record OneCDocument(string? Ref, string? Name);
public sealed record OneCAck(bool? Ok, List<OneCDocument>? Documents, string? Error);

/// <summary>
/// Обмен с 1С (contracts/onec-api-v1.md, ADR-0012). Вызывает всегда 1С. Запись справочников и заданий идёт по одному
/// запросу за раз (advisory-блокировка): у 1С одно регламентное задание, а два наложившихся не должны мешать друг другу.
/// </summary>
public static class OneCApi
{
    public const int MaxObjects = 1000;
    public const int MaxTasks = 100;
    private const int MaxRef = 100;
    private const int MaxText = 500;
    private const decimal MaxQty = 1_000_000_000_000m;
    /// <summary>Только то, что умеет приложение: принятое, но невидимое на ТСД задание хуже отказа.</summary>
    private static readonly string[] Kinds = ["inventory", "shipment", "receipt"];
    private static readonly string[] Finished = ["finished", "sending", "done", "error"];

    // ------------------------------------------------------------------ Ключ
    private static string KeyHash(string key) => Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(key)));

    /// <summary>Новый ключ; прежний перестаёт действовать. Сам ключ нигде не хранится.</summary>
    public static async Task<string> CreateKeyAsync(NpgsqlDataSource ds, CancellationToken ct)
    {
        var key = "signa-" + Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(24));
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        await LockAsync(c, tx, ct);
        await Exec(c, tx, "update onec_link set revoked_at = now() where revoked_at is null", ct);
        await Exec(c, tx, "insert into onec_link (key_hash) values ($1)", ct, T(KeyHash(key)));
        await Exec(c, tx, "insert into audit_log (actor, action) values ('panel', 'onec.key')", ct);
        await tx.CommitAsync(ct);
        return key;
    }

    public static async Task AuthenticateAsync(HttpContext http, NpgsqlDataSource ds)
    {
        var h = http.Request.Headers.Authorization.ToString();
        if (h.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase) && h.Length < 200)
        {
            await using var c = await ds.OpenConnectionAsync(http.RequestAborted);
            if (await Exec(c, null, "update onec_link set last_seen = now() where key_hash = $1 and revoked_at is null", http.RequestAborted, T(KeyHash(h[7..].Trim()))) == 1)
                return;
        }
        throw new ApiException(401, "bad_key", "err.bad_key");
    }

    public static async Task<object> HelloAsync(NpgsqlDataSource ds, OneCHello? req, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await Exec(c, null, "update onec_link set info = jsonb_build_object('config', $1::text, 'config_version', $2::text, 'extension_version', $3::text) where revoked_at is null",
            ct, T(Cut(req?.Config, 100)), T(Cut(req?.ConfigVersion, 50)), T(Cut(req?.ExtensionVersion, 50)));
        return new { service_version = Health.HealthService.Version, api = 1, server_time = DateTimeOffset.UtcNow, max_objects = MaxObjects, max_tasks = MaxTasks };
    }

    // ------------------------------------------------------------------ Справочники
    public static async Task<OneCCatalogReply> CatalogAsync(NpgsqlDataSource ds, OneCCatalog? req, CancellationToken ct)
    {
        var (warehouses, users, items) = (req?.Warehouses ?? [], req?.Users ?? [], req?.Items ?? []);
        if (warehouses.Count + users.Count + items.Count > MaxObjects) throw ApiException.Validation("too_many");
        var errors = new List<OneCError>();
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        await LockAsync(c, tx, ct);

        var wh = Valid(warehouses, "warehouse", w => w?.Ref, w => w.Name, errors);
        if (wh.Count > 0)
            await Exec(c, tx, """
                insert into warehouse (source, ext_id, name, uses_tsd, deleted)
                select '1c', r, n, true, d from unnest($1::text[], $2::text[], $3::bool[]) x(r, n, d) order by r
                on conflict (source, ext_id) where ext_id is not null do update set name = excluded.name, deleted = excluded.deleted
                    where (warehouse.name, warehouse.deleted) is distinct from (excluded.name, excluded.deleted)
                """, ct, A(wh.Select(x => x.Ref!)), A(wh.Select(x => Cut(x.Name, MaxText)!)), A(wh.Select(x => x.Deleted)));

        var good = Valid(items, "item", i => i?.Ref, i => i.Name, errors);
        if (good.Count > 0) await ItemsAsync(c, tx, good, errors, ct);

        var people = Valid(users, "user", u => u?.Ref, u => u.Name, errors);
        if (people.Count > 0) await UsersAsync(c, tx, people, errors, ct);

        await tx.CommitAsync(ct);
        return new OneCCatalogReply(new OneCApplied(wh.Count, people.Count, good.Count), errors);
    }

    private static List<T> Valid<T>(List<T> list, string kind, Func<T, string?> reference, Func<T, string?> name, List<OneCError> errors)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var ok = new List<T>(list.Count);
        foreach (var x in list)
        {
            var r = reference(x);
            if (string.IsNullOrWhiteSpace(r) || r.Length > MaxRef) errors.Add(new OneCError(kind, Cut(r, MaxRef), "ref_required"));
            else if (string.IsNullOrWhiteSpace(name(x))) errors.Add(new OneCError(kind, r, "name_required"));
            else if (!seen.Add(r)) errors.Add(new OneCError(kind, r, "duplicate_ref"));
            else ok.Add(x);
        }
        return ok;
    }

    private static async Task ItemsAsync(NpgsqlConnection c, NpgsqlTransaction tx, List<OneCItem> items, List<OneCError> errors, CancellationToken ct)
    {
        await Exec(c, tx, """
            insert into item (source, ext_id, code, article, name, unit_name, measured, uses_marking, deleted, search_text)
            select '1c', r, coalesce(c, ''), a, n, u, m, k, d, lower(regexp_replace(concat_ws('|', c, a, n), '\s+', '', 'g'))
            from unnest($1::text[], $2::text[], $3::text[], $4::text[], $5::text[], $6::bool[], $7::bool[], $8::bool[]) x(r, c, a, n, u, m, k, d) order by r
            on conflict (source, ext_id) where ext_id is not null do update set code = excluded.code, article = excluded.article, name = excluded.name,
                unit_name = excluded.unit_name, measured = excluded.measured, uses_marking = excluded.uses_marking, deleted = excluded.deleted,
                search_text = excluded.search_text
                where (item.code, item.article, item.name, item.unit_name, item.measured, item.uses_marking, item.deleted, item.search_text)
                      is distinct from (excluded.code, excluded.article, excluded.name, excluded.unit_name, excluded.measured, excluded.uses_marking,
                                        excluded.deleted, excluded.search_text)
            """, ct, A(items.Select(x => x.Ref!)), A(items.Select(x => Cut(x.Code, 100))), A(items.Select(x => Cut(x.Article, 100))),
            A(items.Select(x => Cut(x.Name, MaxText)!)), A(items.Select(x => Cut(x.Unit, 50))),
            new NpgsqlParameter { Value = items.Select(x => x.Measured).ToArray(), NpgsqlDbType = NpgsqlDbType.Array | NpgsqlDbType.Boolean },
            A(items.Select(x => x.Marking)), A(items.Select(x => x.Deleted)));

        // Упаковки: в 1С одна упаковка бывает общей для многих товаров (набор упаковок), поэтому ключ — товар + упаковка.
        var packs = new List<(string Item, string Key, string Name, decimal Factor)>();
        var packKeys = new HashSet<string>(StringComparer.Ordinal);
        foreach (var i in items.Where(i => i is { Packages: not null, Deleted: false }))
            foreach (var p in i.Packages!)
            {
                if (p == null || string.IsNullOrWhiteSpace(p.Ref) || p.Ref.Length > MaxRef) errors.Add(new OneCError("package", i.Ref, "ref_required"));
                else if (p.Factor <= 0 || p.Factor >= MaxQty || decimal.Round(p.Factor, 3) != p.Factor) errors.Add(new OneCError("package", i.Ref, "bad_factor", p.Ref));
                else if (packKeys.Add(PackKey(i.Ref!, p.Ref))) packs.Add((i.Ref!, PackKey(i.Ref!, p.Ref), Cut(p.Name, 100) ?? "", p.Factor));
            }
        var withPacks = items.Where(i => i.Packages != null || i.Deleted).Select(i => i.Ref!).ToArray();
        await Exec(c, tx, """
            update package p set deleted = true from item i
            where i.id = p.item_id and i.source = '1c' and i.ext_id = any($1) and p.source = '1c' and not p.deleted and p.ext_id <> all($2)
            """, ct, A(withPacks), A(packs.Select(x => x.Key)));
        if (packs.Count > 0)
            await Exec(c, tx, """
                insert into package (source, ext_id, item_id, name, factor)
                select '1c', x.k, i.id, x.n, x.f from unnest($1::text[], $2::text[], $3::text[], $4::numeric[]) x(r, k, n, f)
                join item i on i.source = '1c' and i.ext_id = x.r order by x.k
                on conflict (source, ext_id) where ext_id is not null do update set name = excluded.name, factor = excluded.factor, deleted = false
                    where (package.name, package.factor, package.deleted) is distinct from (excluded.name, excluded.factor, false)
                """, ct, A(packs.Select(x => x.Item)), A(packs.Select(x => x.Key)), A(packs.Select(x => x.Name)), A(packs.Select(x => x.Factor)));

        // Один код у нескольких товаров допустим: товар выберет кладовщик на ТСД.
        var codes = new Dictionary<(string Value, string Item), string?>();
        foreach (var i in items.Where(i => i is { Barcodes: not null, Deleted: false }))
            foreach (var b in i.Barcodes!)
            {
                var check = BarcodeValidator.Check(b?.Value);
                if (!check.Ok || check.Kind == CodeKind.Marking) { errors.Add(new OneCError("item", i.Ref, "bad_barcode", Cut(b?.Value, 200))); continue; }
                codes.TryAdd((check.Value!, i.Ref!), string.IsNullOrWhiteSpace(b!.Package) ? null : PackKey(i.Ref!, b.Package));
            }
        // Сначала снимаются лишние коды: удаление приходит на ТСД раньше нового владельца.
        await Exec(c, tx, """
            update barcode b set deleted = true from item i
            where i.id = b.item_id and i.source = '1c' and i.ext_id = any($1) and not b.deleted
              and (i.deleted or b.source = '1c')
              and not exists (select 1 from unnest($2::text[], $3::text[]) x(v, r) where x.v = b.value and x.r = i.ext_id)
            """, ct, A(items.Where(i => i.Barcodes != null || i.Deleted).Select(i => i.Ref!)), A(codes.Keys.Select(x => x.Value)), A(codes.Keys.Select(x => x.Item)));
        if (codes.Count == 0) return;
        // Штрихкод из 1С главнее загруженного из Excel или привязанного на ТСД.
        await Exec(c, tx, """
            update barcode b set deleted = true from item i
            where b.value = any($1) and b.source <> '1c' and not b.deleted and i.id = b.item_id
              and not exists (select 1 from unnest($1::text[], $2::text[]) x(v, r) where x.v = b.value and i.source = '1c' and x.r = i.ext_id)
            """, ct, A(codes.Keys.Select(x => x.Value)), A(codes.Keys.Select(x => x.Item)));

        await using var cmd = new NpgsqlCommand("""
            with x as (
                select x.v, x.r, x.p as pk, i.id as item_id, p.id as package_id
                from unnest($1::text[], $2::text[], $3::text[]) x(v, r, p)
                join item i on i.source = '1c' and i.ext_id = x.r
                left join package p on p.source = '1c' and p.ext_id = x.p and not p.deleted),
            ok as (select * from x where pk is null or package_id is not null),
            ins as (
                insert into barcode (value, item_id, package_id, source)
                select v, item_id, package_id, '1c' from ok order by v, item_id
                on conflict (value, item_id) do update set variant_id = null, package_id = excluded.package_id, source = '1c', deleted = false
                    where (barcode.package_id, barcode.source, barcode.deleted) is distinct from (excluded.package_id, '1c', false))
            select v, r, 'package_not_found' from x where pk is not null and package_id is null
            """, c, tx);
        foreach (var p in new[] { A(codes.Keys.Select(x => x.Value)), A(codes.Keys.Select(x => x.Item)), A(codes.Values) }) cmd.Parameters.Add(p);
        await using var rd = await cmd.ExecuteReaderAsync(ct);
        while (await rd.ReadAsync(ct)) errors.Add(new OneCError("item", rd.GetString(1), rd.GetString(2), rd.GetString(0)));
    }

    private static string PackKey(string item, string package) => item + "/" + package;

    private static async Task UsersAsync(NpgsqlConnection c, NpgsqlTransaction tx, List<OneCUser> users, List<OneCError> errors, CancellationToken ct)
    {
        await UsersPages.LockAsync(c, tx, ct);
        foreach (var u in users.OrderBy(u => u.Ref, StringComparer.Ordinal))
        {
            var active = u.Active ?? true;
            long id;
            string? hash;
            await using (var q = new NpgsqlCommand("""
                insert into app_user (ext_id, name, role, lang, active) values ($1, $2, 'picker', coalesce($3, 'ru'), $4)
                on conflict (ext_id) where ext_id is not null do update set name = excluded.name, lang = coalesce($3, app_user.lang), active = excluded.active,
                    deleted = false,
                    updated_at = case when (app_user.name, app_user.lang, app_user.active, app_user.deleted)
                                           is distinct from (excluded.name, coalesce($3, app_user.lang), excluded.active, false) then now() else app_user.updated_at end
                returning id, pin_hash
                """, c, tx))
            {
                foreach (var p in new[] { T(u.Ref), T(Cut(u.Name, 100)), T(PanelText.IsSupported(u.Lang) ? u.Lang : null), new NpgsqlParameter { Value = active } }) q.Parameters.Add(p);
                await using var r = await q.ExecuteReaderAsync(ct);
                await r.ReadAsync(ct);
                (id, hash) = (r.GetInt64(0), r.IsDBNull(1) ? null : r.GetString(1));
            }
            if (string.IsNullOrEmpty(u.Pin)) continue;
            if (!PinHash.IsValidPin(u.Pin)) { errors.Add(new OneCError("user", u.Ref, "bad_pin")); continue; }
            if (active && await UsersPages.PinTakenAsync(c, tx, u.Pin, id, ct)) { errors.Add(new OneCError("user", u.Ref, "pin_taken")); continue; }
            if (PinHash.Verify(u.Pin, hash)) continue; // тот же PIN: хеш не меняем, лишней синхронизации нет
            await Exec(c, tx, "update app_user set pin_hash = $2, updated_at = now() where id = $1", ct, new NpgsqlParameter { Value = id }, T(PinHash.Hash(u.Pin)));
        }
    }

    // ------------------------------------------------------------------ Задания
    public static async Task<object> TasksAsync(NpgsqlDataSource ds, OneCTasks? req, CancellationToken ct)
    {
        var tasks = req?.Tasks ?? [];
        if (tasks.Count > MaxTasks) throw ApiException.Validation("too_many");
        var replies = new List<OneCTaskReply>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        await using var c = await ds.OpenConnectionAsync(ct);
        foreach (var t in tasks)
        {
            if (Check(t, seen) is { } bad) { replies.Add(bad); continue; }
            await using var tx = await c.BeginTransactionAsync(ct);
            await LockAsync(c, tx, ct);
            var reply = await TaskAsync(c, tx, t, ct);
            if (reply.Result == "error") await tx.RollbackAsync(ct);
            else await tx.CommitAsync(ct);
            replies.Add(reply);
        }
        return new { tasks = replies };
    }

    private static OneCTaskReply? Check(OneCTask? t, HashSet<string> seen)
    {
        OneCTaskReply Bad(string code, string? value = null) => new(Cut(t?.Ref, MaxRef), "error", Code: code, Value: value);
        if (string.IsNullOrWhiteSpace(t?.Ref) || t.Ref.Length > MaxRef) return Bad("ref_required");
        if (!seen.Add(t.Ref)) return Bad("duplicate_ref");
        if (t.Cancelled) return null;
        if (!Kinds.Contains(t.Kind)) return Bad("bad_kind", Cut(t.Kind, 50));
        if (string.IsNullOrWhiteSpace(t.Number)) return Bad("number_required");
        var items = new HashSet<string>(StringComparer.Ordinal);
        foreach (var l in t.Lines ?? [])
        {
            if (string.IsNullOrWhiteSpace(l?.Item)) return Bad("item_not_found", "");
            if (!items.Add(l.Item)) return Bad("duplicate_line", Cut(l.Item, MaxRef));
            if (l.Plan == null && OpSettings.OneDevice(t.Kind)) return Bad("bad_plan", Cut(l.Item, MaxRef)); // не с чем сравнивать
            if (l.Plan is { } p && (p < 0 || p >= MaxQty || decimal.Round(p, 3) != p)) return Bad("bad_plan", Cut(l.Item, MaxRef));
        }
        return null;
    }

    private static async Task<OneCTaskReply> TaskAsync(NpgsqlConnection c, NpgsqlTransaction tx, OneCTask t, CancellationToken ct)
    {
        long id = 0;
        var status = "";
        var version = 0;
        await using (var q = new NpgsqlCommand("select id, status, version from task where source = '1c' and ext_id = $1 for update", c, tx))
        {
            q.Parameters.Add(T(t.Ref));
            await using var r = await q.ExecuteReaderAsync(ct);
            if (await r.ReadAsync(ct)) (id, status, version) = (r.GetInt64(0), r.GetString(1), r.GetInt32(2));
        }
        if (Finished.Contains(status)) return new OneCTaskReply(t.Ref, "closed", status, version);
        if (t.Cancelled)
        {
            if (id != 0 && status != "cancelled")
            {
                await Exec(c, tx, "update task set status = 'cancelled', version = version + 1 where id = $1", ct, new NpgsqlParameter { Value = id });
                await Exec(c, tx, "update task_executor set released_at = now() where task_id = $1 and released_at is null", ct, new NpgsqlParameter { Value = id });
                version++;
            }
            return new OneCTaskReply(t.Ref, "cancelled", "cancelled", version);
        }

        long? warehouse = null;
        if (!string.IsNullOrWhiteSpace(t.Warehouse))
        {
            warehouse = await Scalar<long?>(c, tx, "select id from warehouse where source = '1c' and ext_id = $1", ct, T(t.Warehouse));
            if (warehouse == null) return new OneCTaskReply(t.Ref, "error", Code: "warehouse_not_found", Value: Cut(t.Warehouse, MaxRef));
        }
        var refs = (t.Lines ?? []).Select(l => l.Item!).ToArray();
        if (await Scalar<string>(c, tx, "select r from unnest($1::text[]) r where not exists (select 1 from item where source = '1c' and ext_id = r) limit 1", ct, A(refs)) is { } missing)
            return new OneCTaskReply(t.Ref, "error", Code: "item_not_found", Value: Cut(missing, MaxRef));

        var isNew = id == 0;
        var changed = 0;
        // Отгрузка и приёмка: один исполнитель, план виден всегда (ADR-0013, ADR-0014).
        var inventory = t.Kind == "inventory";
        NpgsqlParameter[] head =
        [
            T(t.Kind), T(Cut(t.Number, 100)), new() { Value = (object?)t.Date ?? DBNull.Value, NpgsqlDbType = NpgsqlDbType.Date },
            new() { Value = (object?)warehouse ?? DBNull.Value, NpgsqlDbType = NpgsqlDbType.Bigint }, T(Cut(t.Counterparty, MaxText)),
            new() { Value = inventory && (t.Multi ?? true) }, new() { Value = inventory && t.ShowPlan is { } show ? show : DBNull.Value, NpgsqlDbType = NpgsqlDbType.Boolean },
        ];
        if (isNew)
        {
            id = (await Scalar<long?>(c, tx, """
                insert into task (kind, source, number, doc_date, warehouse_id, counterparty, multi_executor, settings, ext_id)
                values ($1, '1c', $2, $3, $4, $5, $6, case when $7 is null then '{}'::jsonb else jsonb_build_object('show_plan', $7) end, $8) returning id
                """, ct, [.. head, T(t.Ref)]))!.Value;
            await Exec(c, tx, "insert into task_source (task_id, ext_id, number, doc_date) select id, ext_id, number, doc_date from task where id = $1", ct, new NpgsqlParameter { Value = id });
        }
        else
        {
            changed += await Exec(c, tx, """
                update task set kind = $1, number = $2, doc_date = $3, warehouse_id = $4, counterparty = $5, multi_executor = $6,
                       settings = case when $7 is null then settings else settings || jsonb_build_object('show_plan', $7) end
                where id = $8 and (kind, number, doc_date, warehouse_id, counterparty, multi_executor, (settings->>'show_plan')::boolean)
                      is distinct from ($1, $2, $3, $4, $5, $6, coalesce($7, (settings->>'show_plan')::boolean))
                """, ct, [.. head, new NpgsqlParameter { Value = id }]);
            // Документ вернули в работу: отсканированное на месте.
            changed += await Exec(c, tx, """
                update task set status = case when exists (select 1 from scan_event where task_id = $1) then 'paused' else 'new' end
                where id = $1 and status = 'cancelled'
                """, ct, new NpgsqlParameter { Value = id });
        }

        NpgsqlParameter[] Lines() => [new() { Value = id }, A(refs), new() { Value = t.Lines?.Select(l => l.Plan).ToArray() ?? [], NpgsqlDbType = NpgsqlDbType.Array | NpgsqlDbType.Numeric }];
        const string source = """
            with n as (select i.id as item_id, x.plan, x.o from unnest($2::text[], $3::numeric[]) with ordinality x(r, plan, o)
                       join item i on i.source = '1c' and i.ext_id = x.r)
            """;
        // Строка, добавленная сканом «не из задания», становится строкой документа вместе с уже посчитанным.
        changed += await Exec(c, tx, source + """
            update task_line l set plan = n.plan, removed = false, ext_line_id = '1c' from n
            where l.task_id = $1 and l.item_id = n.item_id and l.package_id is null and l.variant_id is null
              and (l.plan, l.removed, l.ext_line_id is null) is distinct from (n.plan, false, false)
            """, ct, Lines());
        changed += await Exec(c, tx, source + """
            insert into task_line (task_id, line_no, item_id, plan, ext_line_id)
            select $1, (select coalesce(max(line_no), 0) from task_line where task_id = $1) + row_number() over (order by n.o), n.item_id, n.plan, '1c' from n
            where not exists (select 1 from task_line l where l.task_id = $1 and l.item_id = n.item_id and l.package_id is null and l.variant_id is null)
            """, ct, Lines());
        const string gone = "l.task_id = $1 and l.ext_line_id is not null and not exists (select 1 from n where n.item_id = l.item_id)";
        changed += await Exec(c, tx, source + $"delete from task_line l where {gone} and not exists (select 1 from scan_event e where e.line_id = l.id)", ct, Lines());
        changed += await Exec(c, tx, source + $"update task_line l set removed = true where {gone} and not l.removed", ct, Lines());

        if (!isNew && changed > 0) await Exec(c, tx, "update task set version = version + 1 where id = $1", ct, new NpgsqlParameter { Value = id });
        await using var s = new NpgsqlCommand("select status, version from task where id = $1", c, tx) { Parameters = { new NpgsqlParameter { Value = id } } };
        await using var sr = await s.ExecuteReaderAsync(ct);
        await sr.ReadAsync(ct);
        return new OneCTaskReply(t.Ref, isNew ? "created" : changed > 0 ? "updated" : "unchanged", sr.GetString(0), sr.GetInt32(1));
    }

    // ------------------------------------------------------------------ Результаты
    public static async Task<object> ResultsAsync(NpgsqlDataSource ds, int? limit, CancellationToken ct)
    {
        var n = limit ?? 20;
        if (n is < 1 or > 100) throw ApiException.Validation("limit", "limit");
        await using var c = await ds.OpenConnectionAsync(ct);
        var list = await LoadAsync(c, "o.state = 'pending' order by o.id limit $1", new NpgsqlParameter { Value = n + 1 }, ct);
        return new { results = list.Take(n), has_more = list.Count > n };
    }

    public static async Task<object> ResultAsync(NpgsqlDataSource ds, Guid uuid, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        return (await LoadAsync(c, "o.uuid = $1", new NpgsqlParameter { Value = uuid }, ct)).FirstOrDefault() ?? throw ApiException.NotFound("result");
    }

    /// <summary>Число запросов не зависит от числа результатов и строк.</summary>
    private static async Task<List<OneCResult>> LoadAsync(NpgsqlConnection c, string where, NpgsqlParameter arg, CancellationToken ct)
    {
        var heads = new List<(long Task, OneCResult Result)>();
        await using (var q = new NpgsqlCommand($"""
            select t.id, o.uuid, t.ext_id, t.kind, t.number, t.finished_at, t.finish_comment from outbox o join task t on t.id = o.task_id
            where o.target = '1c' and {where}
            """, c))
        {
            q.Parameters.Add(arg);
            await using var r = await q.ExecuteReaderAsync(ct);
            while (await r.ReadAsync(ct))
                heads.Add((r.GetInt64(0), new OneCResult(r.GetGuid(1), r.GetString(2), r.GetString(3), r.GetString(4),
                    r.IsDBNull(5) ? null : new DateTimeOffset(r.GetDateTime(5), TimeSpan.Zero), [], [], [], r.IsDBNull(6) ? null : r.GetString(6))));
        }
        if (heads.Count == 0) return [];
        var byTask = heads.ToDictionary(h => h.Task, h => h.Result);
        await using var b = new NpgsqlBatch(c);
        foreach (var sql in new[]
                 {
                     // Факт и план — в базовых единицах; строки упаковок одного товара складываются. Строка, убранная из документа, — без плана.
                     """
                     select l.task_id, i.source, i.ext_id, i.code, i.name, sum(l.plan) filter (where not l.removed), sum(l.fact)
                     from task_line l join item i on i.id = l.item_id
                     where l.task_id = any($1) and (not l.removed or l.fact <> 0) group by l.task_id, i.id order by l.task_id, min(l.line_no)
                     """,
                     "select task_id, value, scan_count from unknown_barcode where task_id = any($1) and item_id is null order by task_id, id",
                     """
                     select distinct e.task_id, u.ext_id from scan_event e join app_user u on u.id = e.user_id
                     where e.task_id = any($1) and e.reject is null and u.ext_id is not null order by e.task_id, u.ext_id
                     """,
                 })
        {
            var cmd = new NpgsqlBatchCommand(sql);
            cmd.Parameters.Add(new NpgsqlParameter { Value = byTask.Keys.ToArray() });
            b.BatchCommands.Add(cmd);
        }
        await using var rd = await b.ExecuteReaderAsync(ct);
        while (await rd.ReadAsync(ct))
        {
            var own = rd.GetString(1) == "1c" && !rd.IsDBNull(2);
            byTask[rd.GetInt64(0)].Lines.Add(new OneCResultLine(own ? rd.GetString(2) : null, own ? null : rd.GetString(3), own ? null : rd.GetString(4),
                rd.IsDBNull(5) ? null : rd.GetDecimal(5), rd.GetDecimal(6)));
        }
        await rd.NextResultAsync(ct);
        while (await rd.ReadAsync(ct)) byTask[rd.GetInt64(0)].Unknown.Add(new OneCUnknown(rd.GetString(1), rd.GetInt32(2)));
        await rd.NextResultAsync(ct);
        while (await rd.ReadAsync(ct)) byTask[rd.GetInt64(0)].Users.Add(rd.GetString(1));
        return heads.Select(h => h.Result).ToList();
    }

    public static async Task<object> AckAsync(NpgsqlDataSource ds, Guid uuid, OneCAck? req, CancellationToken ct)
    {
        if (req?.Ok is not { } ok) throw ApiException.Validation("ok", "ok");
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        var state = await Scalar<string>(c, tx, "select state from outbox where uuid = $1 and target = '1c' for update", ct, new NpgsqlParameter { Value = uuid })
                    ?? throw ApiException.NotFound("result");
        var next = ok ? "done" : "error";
        if (state == "done")
        {
            if (!ok) throw new ApiException(409, "already_done", "err.already_done");
            return new { uuid, status = "done" };
        }
        var documents = ApiJson.Write((req.Documents ?? []).Take(20).Select(d => new OneCDocument(Cut(d?.Ref, MaxRef), Cut(d?.Name, MaxText))));
        await Exec(c, tx, """
            with o as (update outbox set state = $2, attempts = attempts + 1, error_text = $3, done_at = case when $2 = 'done' then now() end,
                              result = $4::jsonb where uuid = $1 returning task_id)
            update task t set status = $2 from o where t.id = o.task_id
            """, ct, new NpgsqlParameter { Value = uuid }, T(next), T(ok ? null : Cut(req.Error, 2000) ?? ""), T(documents));
        await tx.CommitAsync(ct);
        return new { uuid, status = next };
    }

    // ------------------------------------------------------------------ Мелочи
    private static Task LockAsync(NpgsqlConnection c, NpgsqlTransaction tx, CancellationToken ct) =>
        Exec(c, tx, "select pg_advisory_xact_lock(hashtext('signa.onec'))", ct);

    private static async Task<int> Exec(NpgsqlConnection c, NpgsqlTransaction? tx, string sql, CancellationToken ct, params NpgsqlParameter[] args)
    {
        await using var cmd = new NpgsqlCommand(sql, c, tx);
        cmd.Parameters.AddRange(args);
        return await cmd.ExecuteNonQueryAsync(ct);
    }

    private static async Task<TValue?> Scalar<TValue>(NpgsqlConnection c, NpgsqlTransaction tx, string sql, CancellationToken ct, params NpgsqlParameter[] args)
    {
        await using var cmd = new NpgsqlCommand(sql, c, tx);
        cmd.Parameters.AddRange(args);
        return await cmd.ExecuteScalarAsync(ct) is TValue v ? v : default;
    }

    private static NpgsqlParameter T(string? s) => new() { Value = (object?)s ?? DBNull.Value, NpgsqlDbType = NpgsqlDbType.Text };
    private static NpgsqlParameter A(IEnumerable<string?> s) => new() { Value = s.ToArray(), NpgsqlDbType = NpgsqlDbType.Array | NpgsqlDbType.Text };
    private static NpgsqlParameter A(IEnumerable<bool> s) => new() { Value = s.ToArray() };
    private static NpgsqlParameter A(IEnumerable<decimal> s) => new() { Value = s.ToArray() };
    private static string? Cut(string? s, int max) => string.IsNullOrWhiteSpace(s) ? null : s.Trim().Length <= max ? s.Trim() : s.Trim()[..max];
}
