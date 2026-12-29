using System.Data;
using System.Text.Json;
using Npgsql;
using Signa.Data.Sync;

namespace Signa.Service.Api;

public sealed record SyncWarehouse(long Id, string Name, bool Deleted);
public sealed record SyncUser(Guid Uuid, string Name, string Role, string? PinHash, string? BadgeHash, string Lang, bool Deleted);
public sealed record SyncSetting(string Key, string Scope, JsonElement Value);
public sealed record SyncPreset(long Id, string Vendor, string? ModelPattern, JsonElement Actions, JsonElement Extras, bool Confirmed, bool Deleted);
public sealed record SyncTask(Guid Uuid, string Kind, string Number, DateOnly? Date, long? Warehouse, string? Counterparty, string Status,
    int Version, bool MultiExecutor);
public sealed record SyncItem(long Id, string Code, string? Article, string Name, string? Unit, bool UsesMarking, bool Deleted, bool? Measured);
public sealed record SyncPackage(long Id, long Item, string Name, decimal Factor, bool Deleted);

public sealed record SyncResponse(string Cursor, bool HasMore, string Scope, DateTimeOffset ServerTime)
{
    public List<SyncWarehouse>? Warehouses { get; init; }
    public List<SyncUser>? Users { get; init; }
    public List<SyncSetting>? Settings { get; init; }
    public List<SyncPreset>? Presets { get; init; }
    public List<SyncTask>? Tasks { get; init; }
    public List<SyncItem>? Items { get; init; }
    public List<SyncPackage>? Packages { get; init; }
    public List<SyncBarcode>? Barcodes { get; init; }
}

public sealed record SyncBarcode(long Id, string Value, long Item, long? Package, bool Deleted);

/// <summary>
/// GET /api/v1/sync?since=&lt;cursor&gt;&amp;limit=&amp;scope=base|catalog (ADR-0006, ADR-0007). Два потока со своими курсорами:
/// base — склады, пользователи, настройки, пресеты, задания (всегда); catalog — товары, упаковки, штрихкоды (ТСД
/// включает, если держит справочник у себя). Лента и строки читаются в одном снимке (repeatable read), строки — по
/// одному запросу на таблицу, число запросов не зависит от объёма.
/// </summary>
public static class SyncApi
{
    public static readonly string[] BaseTables = ["warehouse", "app_user", "setting", "scanner_preset", "task"];
    public static readonly string[] CatalogTables = ["item", "package", "barcode"];
    public const int DefaultLimit = 5000;

    public static async Task<SyncResponse> ReadAsync(NpgsqlDataSource ds, string? since, int? limit, string? scope, CancellationToken ct)
    {
        if (!SyncCursor.TryParse(since, out var cursor)) throw ApiException.Validation("since", "since");
        var lim = limit ?? DefaultLimit;
        if (lim is < 1 or > ChangeFeed.MaxLimit) throw ApiException.Validation("limit", "limit");
        scope = string.IsNullOrEmpty(scope) ? "base" : scope;
        var tables = scope switch
        {
            "base" => BaseTables,
            "catalog" => CatalogTables,
            _ => throw ApiException.Validation("scope", "scope"),
        };

        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(IsolationLevel.RepeatableRead, ct);
        var page = await ChangeFeed.ReadAsync(c, cursor, lim, tables, ct);
        var ids = tables.ToDictionary(t => t, t => page.Changes.Where(x => x.Table == t).Select(x => x.Id).ToArray());
        var resp = new SyncResponse(page.Next.ToString(), page.HasMore, scope, DateTimeOffset.UtcNow);

        await using var b = new NpgsqlBatch(c, tx);
        void Add(string sql, string table)
        {
            var cmd = new NpgsqlBatchCommand(sql);
            cmd.Parameters.Add(new NpgsqlParameter { Value = ids[table] });
            b.BatchCommands.Add(cmd);
        }
        if (scope == "base")
        {
            Add("select id, name, deleted from warehouse where id = any($1) order by rev_xid, rev", "warehouse");
            Add("select uuid, name, role, pin_hash, badge_hash, lang, deleted or not active from app_user where id = any($1) order by rev_xid, rev", "app_user");
            Add("select key, scope, value::text from setting where id = any($1) order by rev_xid, rev", "setting");
            Add("select id, vendor, model_pattern, actions::text, extras::text, confirmed, deleted from scanner_preset where id = any($1) order by rev_xid, rev", "scanner_preset");
            Add("select uuid, kind, number, doc_date, warehouse_id, counterparty, status, version, multi_executor from task where id = any($1) order by rev_xid, rev", "task");
            await using var r = await b.ExecuteReaderAsync(ct);
            var wh = new List<SyncWarehouse>();
            while (await r.ReadAsync(ct)) wh.Add(new SyncWarehouse(r.GetInt64(0), r.GetString(1), r.GetBoolean(2)));
            await r.NextResultAsync(ct);
            var users = new List<SyncUser>();
            while (await r.ReadAsync(ct))
                users.Add(new SyncUser(r.GetGuid(0), r.GetString(1), r.GetString(2), r.IsDBNull(3) ? null : r.GetString(3), r.IsDBNull(4) ? null : r.GetString(4), r.GetString(5), r.GetBoolean(6)));
            await r.NextResultAsync(ct);
            var settings = new List<SyncSetting>();
            while (await r.ReadAsync(ct)) settings.Add(new SyncSetting(r.GetString(0), r.GetString(1), JsonDocument.Parse(r.GetString(2)).RootElement.Clone()));
            await r.NextResultAsync(ct);
            var presets = new List<SyncPreset>();
            while (await r.ReadAsync(ct))
                presets.Add(new SyncPreset(r.GetInt64(0), r.GetString(1), r.IsDBNull(2) ? null : r.GetString(2),
                    JsonDocument.Parse(r.GetString(3)).RootElement.Clone(), JsonDocument.Parse(r.GetString(4)).RootElement.Clone(), r.GetBoolean(5), r.GetBoolean(6)));
            await r.NextResultAsync(ct);
            var tasks = new List<SyncTask>();
            while (await r.ReadAsync(ct))
                tasks.Add(new SyncTask(r.GetGuid(0), r.GetString(1), r.GetString(2), r.IsDBNull(3) ? null : r.GetFieldValue<DateOnly>(3),
                    r.IsDBNull(4) ? null : r.GetInt64(4), r.IsDBNull(5) ? null : r.GetString(5), r.GetString(6), r.GetInt32(7), r.GetBoolean(8)));
            resp = resp with { Warehouses = wh, Users = users, Settings = settings, Presets = presets, Tasks = tasks };
        }
        else
        {
            Add("select id, code, article, name, unit_name, uses_marking, deleted, measured from item where id = any($1) order by rev_xid, rev", "item");
            Add("select id, item_id, name, factor, deleted from package where id = any($1) order by rev_xid, rev", "package");
            Add("select id, value, item_id, package_id, deleted from barcode where id = any($1) order by rev_xid, rev", "barcode");
            await using var r = await b.ExecuteReaderAsync(ct);
            var items = new List<SyncItem>();
            while (await r.ReadAsync(ct))
                items.Add(new SyncItem(r.GetInt64(0), r.GetString(1), r.IsDBNull(2) ? null : r.GetString(2), r.GetString(3),
                    r.IsDBNull(4) ? null : r.GetString(4), r.GetBoolean(5), r.GetBoolean(6), r.IsDBNull(7) ? null : r.GetBoolean(7)));
            await r.NextResultAsync(ct);
            var packages = new List<SyncPackage>();
            while (await r.ReadAsync(ct)) packages.Add(new SyncPackage(r.GetInt64(0), r.GetInt64(1), r.GetString(2), r.GetDecimal(3), r.GetBoolean(4)));
            await r.NextResultAsync(ct);
            var barcodes = new List<SyncBarcode>();
            while (await r.ReadAsync(ct))
                barcodes.Add(new SyncBarcode(r.GetInt64(0), r.GetString(1), r.GetInt64(2), r.IsDBNull(3) ? null : r.GetInt64(3), r.GetBoolean(4)));
            resp = resp with { Items = items, Packages = packages, Barcodes = barcodes };
        }
        await tx.CommitAsync(ct);
        return resp;
    }
}
