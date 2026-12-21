using System.Globalization;
using System.Text.Json;
using Npgsql;
using Signa.Exchange.Codes;

namespace Signa.Service.Api;

public sealed record HeartbeatRequest(
    string? AppVersion, string? ScannerPreset, int? Battery, int? Unsent, string? Model, string? Android, string? T, string? Tz, string? LastError);

public sealed record HeartbeatResponse(DateTimeOffset ServerTime, long? ClockSkewMs);

public sealed record DiagEntry(string? T, string? Kind, JsonElement Data);
public sealed record DiagRequest(List<DiagEntry>? Entries);

public sealed record BindRequest(Guid Uuid, string? Value, string? CodeType, long Item, long? Package, Guid? User);
public sealed record BindResponse(Guid Uuid, string Value, long Item, long? Package, string Status);

public sealed record FoundItem(long Id, string Code, string? Article, string Name, string? Unit, bool UsesMarking);
public sealed record BarcodeLookup(string Value, FoundItem Item, PackageOut? Package, string? Warning);

/// <summary>Устройство (heartbeat, журнал) и справочные методы сбора ШК (поиск товара, ШК, привязка).</summary>
public static class DeviceApi
{
    public const int MaxDiagEntries = 100;
    public const int KeepDiagPerDevice = 500;

    public static async Task<HeartbeatResponse> HeartbeatAsync(NpgsqlDataSource ds, DeviceContext dev, HeartbeatRequest? req, CancellationToken ct)
    {
        req ??= new HeartbeatRequest(null, null, null, null, null, null, null, null, null);
        var now = DateTimeOffset.UtcNow;
        long? skew = null;
        string? tz = Cut(req.Tz, 80);
        if (!string.IsNullOrWhiteSpace(req.T)
            && DateTimeOffset.TryParse(req.T, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var dt))
        {
            skew = (long)(now - dt).TotalMilliseconds;
            var off = dt.Offset;
            var offText = (off < TimeSpan.Zero ? "-" : "+") + off.ToString(@"hh\:mm", CultureInfo.InvariantCulture);
            tz = string.IsNullOrWhiteSpace(tz) ? offText : $"{tz} {offText}";
        }
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            update device set app_version = coalesce($2, app_version), scanner_preset = coalesce($3, scanner_preset),
                battery = coalesce($4, battery), unsent = coalesce($5, unsent), model = coalesce($6, model), android = coalesce($7, android),
                clock_skew_ms = coalesce($8, clock_skew_ms), device_tz = coalesce($9, device_tz),
                last_error = coalesce($10, last_error), last_error_at = case when $10 is null then last_error_at else now() end
            where id = $1
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
        cmd.Parameters.Add(Text(req.AppVersion, 50));
        cmd.Parameters.Add(Text(req.ScannerPreset, 100));
        cmd.Parameters.Add(new NpgsqlParameter { Value = req.Battery is { } bt ? (short)Math.Clamp(bt, 0, 100) : DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Smallint });
        cmd.Parameters.Add(new NpgsqlParameter { Value = req.Unsent is { } u ? Math.Max(0, u) : DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Integer });
        cmd.Parameters.Add(Text(req.Model, 100));
        cmd.Parameters.Add(Text(req.Android, 50));
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)skew ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Bigint });
        cmd.Parameters.Add(Text(tz, 120));
        cmd.Parameters.Add(Text(req.LastError, 2000));
        await cmd.ExecuteNonQueryAsync(ct);
        return new HeartbeatResponse(now, skew);
    }

    public static async Task<object> DiagnosticsAsync(NpgsqlDataSource ds, DeviceContext dev, DiagRequest? req, CancellationToken ct)
    {
        var entries = req?.Entries ?? [];
        if (entries.Count > MaxDiagEntries) throw ApiException.Validation("entries_too_many", "entries");
        if (entries.Count == 0) return new { accepted = 0 };
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var b = new NpgsqlBatch(c);
        var ins = new NpgsqlBatchCommand("""
            insert into device_log (device_id, device_time, kind, payload)
            select $1, u.t, u.k, u.p from unnest($2::timestamptz[], $3::text[], $4::jsonb[]) u(t, k, p)
            """);
        ins.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
        ins.Parameters.Add(new NpgsqlParameter
        {
            Value = entries.Select(e => ScanIngest.ParseTime(e.T).Item1).ToArray(),
            NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Array | NpgsqlTypes.NpgsqlDbType.TimestampTz,
        });
        ins.Parameters.Add(new NpgsqlParameter { Value = entries.Select(e => Cut(e.Kind, 40) ?? "info").ToArray() });
        ins.Parameters.Add(new NpgsqlParameter
        {
            Value = entries.Select(e => e.Data.ValueKind == JsonValueKind.Undefined ? "null" : e.Data.GetRawText()).ToArray(),
            NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Array | NpgsqlTypes.NpgsqlDbType.Jsonb,
        });
        b.BatchCommands.Add(ins);
        var trim = new NpgsqlBatchCommand($"""
            delete from device_log where device_id = $1 and id < (
                select id from device_log where device_id = $1 order by id desc offset {KeepDiagPerDevice - 1} limit 1)
            """);
        trim.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
        b.BatchCommands.Add(trim);
        var lastError = entries.LastOrDefault(e => e.Kind == "error");
        if (lastError != null)
        {
            var err = new NpgsqlBatchCommand("update device set last_error = $2, last_error_at = now() where id = $1");
            err.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
            var text = lastError.Data.ValueKind == JsonValueKind.String ? lastError.Data.GetString() : lastError.Data.GetRawText();
            err.Parameters.Add(Text(text, 2000));
            b.BatchCommands.Add(err);
        }
        await b.ExecuteNonQueryAsync(ct);
        return new { accepted = entries.Count };
    }

    public static async Task<BarcodeLookup> LookupAsync(NpgsqlDataSource ds, string value, string? codeType, CancellationToken ct)
    {
        var check = BarcodeValidator.Check(value, ScanIngest.Sym(codeType));
        if (!check.Ok) throw new ApiException(400, "validation", check.Reason!);
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            select i.id, i.code, i.article, i.name, i.unit_name, i.uses_marking, p.id, p.name, p.factor
            from barcode b join item i on i.id = b.item_id and not i.deleted left join package p on p.id = b.package_id
            where b.value = $1 and not b.deleted
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = check.Value! });
        await using var r = await cmd.ExecuteReaderAsync(ct);
        if (!await r.ReadAsync(ct)) throw new ApiException(404, "not_found", "err.barcode_not_found", new Dictionary<string, string> { ["value"] = check.Value! });
        return new BarcodeLookup(check.Value!, new FoundItem(r.GetInt64(0), r.GetString(1), Str(r, 2), r.GetString(3), Str(r, 4), r.GetBoolean(5)),
            r.IsDBNull(6) ? null : new PackageOut(r.GetInt64(6), r.GetInt64(0), r.GetString(7), r.GetDecimal(8)), check.Warning);
    }

    /// <summary>Поиск товара по наименованию, артикулу или коду (trigram-индекс по search_text).</summary>
    public static async Task<List<FoundItem>> SearchAsync(NpgsqlDataSource ds, string? q, int? limit, CancellationToken ct)
    {
        var norm = new string((q ?? "").ToLowerInvariant().Where(ch => !char.IsWhiteSpace(ch)).ToArray());
        if (norm.Length < 2) throw ApiException.Validation("q_short", "q");
        var lim = Math.Clamp(limit ?? 50, 1, 200);
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            select id, code, article, name, unit_name, uses_marking from item
            where not deleted and search_text like '%' || $1 || '%'
            order by (lower(code) = $1) desc, name limit $2
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = norm.Replace("\\", "\\\\").Replace("%", "\\%").Replace("_", "\\_") });
        cmd.Parameters.Add(new NpgsqlParameter { Value = lim });
        var list = new List<FoundItem>();
        await using var r = await cmd.ExecuteReaderAsync(ct);
        while (await r.ReadAsync(ct)) list.Add(new FoundItem(r.GetInt64(0), r.GetString(1), Str(r, 2), r.GetString(3), Str(r, 4), r.GetBoolean(5)));
        return list;
    }

    /// <summary>
    /// Привязка штрихкода к товару со «Сбора ШК»: идемпотентно по uuid; код проверяется фильтром, у кода маркировки
    /// привязывается GTIN. ШК другого товара — barcode_taken (перепривязка — роль старшего, в панели; на ТСД — позже).
    /// </summary>
    public static async Task<BindResponse> BindAsync(NpgsqlDataSource ds, DeviceContext dev, BindRequest? req, CancellationToken ct)
    {
        if (req == null || req.Uuid == Guid.Empty) throw ApiException.Validation("uuid", "uuid");
        var check = BarcodeValidator.Check(req.Value, ScanIngest.Sym(req.CodeType));
        if (!check.Ok) throw new ApiException(400, "validation", check.Reason!);
        var value = check.Value!;
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        await using (var it = new NpgsqlCommand("""
            select (select count(*) from item where id = $1 and not deleted),
                   (select count(*) from package where id = $2 and item_id = $1 and not deleted)
            """, c, tx))
        {
            it.Parameters.Add(new NpgsqlParameter { Value = req.Item });
            it.Parameters.Add(new NpgsqlParameter { Value = (object?)req.Package ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Bigint });
            await using var r = await it.ExecuteReaderAsync(ct);
            await r.ReadAsync(ct);
            if (r.GetInt64(0) == 0) throw ApiException.NotFound("item");
            if (req.Package != null && r.GetInt64(1) == 0) throw ApiException.NotFound("package");
        }
        // Уже есть: тот же uuid (повтор) или тот же код.
        await using (var ex = new NpgsqlCommand("""
            select b.uuid, b.item_id, b.package_id, b.deleted, i.name from barcode b join item i on i.id = b.item_id
            where b.uuid = $1 or b.value = $2 for update of b
            """, c, tx))
        {
            ex.Parameters.Add(new NpgsqlParameter { Value = req.Uuid });
            ex.Parameters.Add(new NpgsqlParameter { Value = value });
            await using var r = await ex.ExecuteReaderAsync(ct);
            if (await r.ReadAsync(ct))
            {
                var same = r.GetInt64(1) == req.Item && (r.IsDBNull(2) ? null : (long?)r.GetInt64(2)) == req.Package;
                var deleted = r.GetBoolean(3);
                var name = r.GetString(4);
                var existingUuid = r.IsDBNull(0) ? (Guid?)null : r.GetGuid(0);
                await r.DisposeAsync();
                if (existingUuid == req.Uuid) return new BindResponse(req.Uuid, value, req.Item, req.Package, "bound");
                if (!deleted)
                {
                    if (same) return new BindResponse(req.Uuid, value, req.Item, req.Package, "exists");
                    throw new ApiException(409, "barcode_taken", "err.barcode_taken", new Dictionary<string, string> { ["item"] = name });
                }
                // Удалённый штрихкод — привязывается заново.
                await using var up = new NpgsqlCommand("""
                    update barcode set item_id = $2, package_id = $3, variant_id = null, source = 'tsd', deleted = false, uuid = $4,
                        bound_user_id = (select id from app_user where uuid = $5), bound_device_id = $6, bound_at = now()
                    where value = $1
                    """, c, tx);
                AddBind(up, value, req, dev);
                await up.ExecuteNonQueryAsync(ct);
                await ResolveUnknownAsync(c, tx, value, req.Item, ct);
                await tx.CommitAsync(ct);
                return new BindResponse(req.Uuid, value, req.Item, req.Package, "bound");
            }
        }
        await using (var ins = new NpgsqlCommand("""
            insert into barcode (value, item_id, package_id, uuid, bound_user_id, bound_device_id, source)
            values ($1, $2, $3, $4, (select id from app_user where uuid = $5), $6, 'tsd')
            """, c, tx))
        {
            AddBind(ins, value, req, dev);
            await ins.ExecuteNonQueryAsync(ct);
        }
        await ResolveUnknownAsync(c, tx, value, req.Item, ct);
        await tx.CommitAsync(ct);
        return new BindResponse(req.Uuid, value, req.Item, req.Package, "bound");
    }

    private static void AddBind(NpgsqlCommand cmd, string value, BindRequest req, DeviceContext dev)
    {
        cmd.Parameters.Add(new NpgsqlParameter { Value = value });
        cmd.Parameters.Add(new NpgsqlParameter { Value = req.Item });
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)req.Package ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Bigint });
        cmd.Parameters.Add(new NpgsqlParameter { Value = req.Uuid });
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)req.User ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid });
        cmd.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
    }

    /// <summary>Код из «Штрихкодов без товара» привязан — отмечаем товар (в выгрузке «без товара» он больше не показывается).</summary>
    private static async Task ResolveUnknownAsync(NpgsqlConnection c, NpgsqlTransaction tx, string value, long item, CancellationToken ct)
    {
        await using var cmd = new NpgsqlCommand("update unknown_barcode set item_id = $2 where value = $1 and item_id is null", c, tx);
        cmd.Parameters.Add(new NpgsqlParameter { Value = value });
        cmd.Parameters.Add(new NpgsqlParameter { Value = item });
        await cmd.ExecuteNonQueryAsync(ct);
    }

    private static string? Cut(string? s, int max) => string.IsNullOrWhiteSpace(s) ? null : s.Length > max ? s[..max] : s;

    private static NpgsqlParameter Text(string? s, int max) =>
        new() { Value = (object?)Cut(s, max) ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text };

    private static string? Str(NpgsqlDataReader r, int i) => r.IsDBNull(i) ? null : r.GetString(i);
}
