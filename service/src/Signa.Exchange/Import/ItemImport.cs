using Npgsql;
using NpgsqlTypes;
using Signa.Exchange.Codes;
using Signa.Exchange.Excel;

namespace Signa.Exchange.Import;

/// <summary>
/// Товары.xlsx (contracts/excel-v1.md §1): слияние по коду. Строки читаются потоком прямо в COPY во временные таблицы,
/// дальше — несколько set-based запросов; число запросов не зависит от числа строк.
/// </summary>
internal static class ItemImport
{
    private const int MaxText = 500;

    private sealed class Head(int row, string name)
    {
        public int Row = row;
        public string Name = name;
        public string? Article;
        public bool? Marking;
        public string? Unit;
    }

    public static async Task RunAsync(NpgsqlConnection c, TableReader reader, ImportReport report, ImportOptions options, CancellationToken ct)
    {
        var layout = FileLayout.Items;
        string Col(string key) => layout.Column(key).TextKey;
        var started = System.Diagnostics.Stopwatch.GetTimestamp();

        await Exec(c, """
            create temp table stg_row (row_no int not null, code text not null, variant text, package text, factor numeric(15,3) not null, barcode text) on commit drop;
            create temp table stg_head (code text primary key, row_no int not null, article text, name text not null, marking boolean, unit text) on commit drop;
            """, ct);

        var auto = await AutoCodes.LoadAsync(c, ct);
        var heads = new Dictionary<string, Head>(StringComparer.Ordinal);
        var barcodes = new Dictionary<string, (string Code, int Row)>(StringComparer.Ordinal);
        await using (var w = await c.BeginBinaryImportAsync(
            "copy stg_row (row_no, code, variant, package, factor, barcode) from stdin (format binary)", ct))
        {
            w.Timeout = TimeSpan.FromSeconds(ImportSql.TimeoutSeconds);
            report.Guessed = reader.Guessed;
            foreach (var r in reader.Rows(layout))
            {
                report.Rows++;
                if (report.Sample.Count < ImportReport.SampleSize)
                {
                    if (report.SampleColumns.Count == 0)
                        report.SampleColumns.AddRange(layout.Columns.Select(x => x.Key).Where(reader.Map.ContainsKey));
                    report.Sample.Add(report.SampleColumns.Select(k => r[k]).ToArray());
                }
                var code = r["code"];
                var name = r["name"];
                if (code == null)
                {
                    // Простой файл «штрихкод + наименование»: код товара подбирается сам.
                    if (r["barcode"] is not { } bc) { report.Error(r.Number, "err.code_or_barcode"); continue; }
                    var check = BarcodeValidator.Check(bc);
                    if (!check.Ok) { report.Error(r.Number, "err.barcode", bc, new LocalizedArg(check.Reason!)); continue; }
                    code = auto.Code(check.Value!, name, isPackage: CellParse.TryDecimal(r["factor"] ?? "1", out var f) && f != 1);
                }
                if (code.Length > 100) { report.Error(r.Number, "err.too_long", new LocalizedArg(Col("code")), 100); continue; }

                if (!heads.TryGetValue(code, out var head))
                {
                    if (name == null) { report.Error(r.Number, "err.required", new LocalizedArg(Col("name"))); continue; }
                    head = new Head(r.Number, Cut(name)!);
                    heads[code] = head;
                }
                else if (name != null && !string.Equals(name, head.Name, StringComparison.Ordinal))
                {
                    report.Error(r.Number, "err.name_conflict", code, head.Row, name);
                }
                head.Article ??= Cut(r["article"]);

                if (!CellParse.TryYesNo(r["marking"], out var marking))
                    report.Error(r.Number, "err.yes_no", new LocalizedArg(Col("marking")), r["marking"]);
                else if (marking != null) head.Marking ??= marking;

                var package = Cut(r["package"]);
                var factorText = r["factor"];
                var factor = 1m;
                if (factorText != null && (!CellParse.TryDecimal(factorText, out factor) || factor <= 0))
                {
                    report.Error(r.Number, "err.positive", new LocalizedArg(Col("factor")), factorText);
                    continue;
                }
                if (CellParse.IsBaseUnit(package) && factor == 1)
                {
                    head.Unit ??= package;
                    package = null;
                }
                if (package == null && factor != 1)
                {
                    report.Error(r.Number, "err.package_required", factor);
                    continue;
                }

                // Штрихкод: фильтр кодов; ошибка штрихкода не отменяет данные товара из строки.
                string? value = null;
                var raw = r["barcode"];
                if (raw != null)
                {
                    var check = BarcodeValidator.Check(raw);
                    if (!check.Ok) report.Error(r.Number, "err.barcode", raw, new LocalizedArg(check.Reason!));
                    else if (barcodes.TryGetValue(check.Value!, out var seen))
                    {
                        if (seen.Code != code) report.Error(r.Number, "err.barcode_dup", check.Value, seen.Code, seen.Row);
                    }
                    else
                    {
                        if (check.Warning != null) report.Warnings++;
                        barcodes[check.Value!] = (code, r.Number);
                        value = check.Value;
                    }
                }

                var variant = Cut(r["variant"]);
                if (variant == null && package == null && value == null) continue; // строка только с товаром — он уже в heads
                await w.StartRowAsync(ct);
                await w.WriteAsync(r.Number, NpgsqlDbType.Integer, ct);
                await w.WriteAsync(code, NpgsqlDbType.Text, ct);
                await WriteNullable(w, variant, ct);
                await WriteNullable(w, package, ct);
                await w.WriteAsync(factor, NpgsqlDbType.Numeric, ct);
                await WriteNullable(w, value, ct);
            }
            await w.CompleteAsync(ct);
        }

        await using (var w = await c.BeginBinaryImportAsync(
            "copy stg_head (code, row_no, article, name, marking, unit) from stdin (format binary)", ct))
        {
            w.Timeout = TimeSpan.FromSeconds(ImportSql.TimeoutSeconds);
            foreach (var (code, h) in heads)
            {
                await w.StartRowAsync(ct);
                await w.WriteAsync(code, NpgsqlDbType.Text, ct);
                await w.WriteAsync(h.Row, NpgsqlDbType.Integer, ct);
                await WriteNullable(w, h.Article, ct);
                await w.WriteAsync(h.Name, NpgsqlDbType.Text, ct);
                if (h.Marking is { } m) await w.WriteAsync(m, NpgsqlDbType.Boolean, ct); else await w.WriteNullAsync(ct);
                await WriteNullable(w, h.Unit, ct);
            }
            await w.CompleteAsync(ct);
        }
        report.ReadMs = System.Diagnostics.Stopwatch.GetElapsedTime(started).TotalMilliseconds;
        started = System.Diagnostics.Stopwatch.GetTimestamp();

        await Exec(c, "analyze stg_row; analyze stg_head", ct);

        const string search = "lower(regexp_replace(concat_ws('|', h.code, h.article, h.name), '\\s+', '', 'g'))";
        report.Count("items_updated", await Exec(c, $"""
            update item i set code = h.code, article = coalesce(h.article, i.article), name = h.name,
                   uses_marking = coalesce(h.marking, i.uses_marking), unit_name = coalesce(h.unit, i.unit_name),
                   search_text = {search.Replace("h.article", "coalesce(h.article, i.article)")}, deleted = false
            from stg_head h
            where i.source = 'excel' and i.ext_id = h.code
              and (i.code, i.article, i.name, i.uses_marking, i.unit_name, i.deleted)
                  is distinct from (h.code, coalesce(h.article, i.article), h.name, coalesce(h.marking, i.uses_marking), coalesce(h.unit, i.unit_name), false)
            """, ct));
        report.Count("items_new", await Exec(c, $"""
            insert into item (source, ext_id, code, article, name, uses_marking, unit_name, search_text)
            select 'excel', h.code, h.code, h.article, h.name, coalesce(h.marking, false), h.unit, {search}
            from stg_head h
            where not exists (select 1 from item i where i.source = 'excel' and i.ext_id = h.code)
            on conflict do nothing
            """, ct));
        report.Count("items_unchanged", heads.Count - report.Counts["items_new"] - report.Counts["items_updated"]);

        // «Проверить файл» откатывает загрузку: autovacuum мог запомнить таблицы пустыми (reltuples = 0), и соединения ниже
        // шли вложенными циклами — минуты вместо секунд. ANALYZE видит и строки этой транзакции; запись с ТСД он не блокирует.
        await Exec(c, "analyze item", ct);

        report.Count("variants_new", await Exec(c, """
            insert into item_variant (source, ext_id, item_id, name)
            select distinct on (r.code, r.variant) 'excel', r.code || '|' || r.variant, i.id, r.variant
            from stg_row r join item i on i.source = 'excel' and i.ext_id = r.code
            where r.variant is not null
            order by r.code, r.variant, r.row_no
            on conflict (source, ext_id) where ext_id is not null do update set deleted = false, item_id = excluded.item_id
                where item_variant.deleted or item_variant.item_id <> excluded.item_id
            """, ct));

        var (pkgNew, pkgUpd) = await CountInserted(c, """
            insert into package (source, ext_id, item_id, name, factor)
            select distinct on (r.code, lower(r.package)) 'excel', r.code || '|' || lower(r.package), i.id, r.package, r.factor
            from stg_row r join item i on i.source = 'excel' and i.ext_id = r.code
            where r.package is not null
            order by r.code, lower(r.package), r.row_no
            on conflict (source, ext_id) where ext_id is not null do update
                set factor = excluded.factor, name = excluded.name, item_id = excluded.item_id, deleted = false
                where (package.factor, package.name, package.item_id, package.deleted)
                      is distinct from (excluded.factor, excluded.name, excluded.item_id, false)
            returning (xmax = 0) as ins
            """, ct);
        report.Count("packages_new", pkgNew);
        report.Count("packages_updated", pkgUpd);

        await Exec(c, "analyze item_variant; analyze package", ct);

        var (bcNew, bcUpd) = await CountInserted(c, """
            insert into barcode (value, item_id, variant_id, package_id, source)
            select distinct on (r.barcode) r.barcode, i.id, v.id, p.id, 'excel'
            from stg_row r
            join item i on i.source = 'excel' and i.ext_id = r.code
            left join item_variant v on v.source = 'excel' and v.ext_id = r.code || '|' || r.variant
            left join package p on p.source = 'excel' and p.ext_id = r.code || '|' || lower(r.package)
            where r.barcode is not null
              and not exists (select 1 from barcode o where o.value = r.barcode and not o.deleted and o.item_id <> i.id)
            order by r.barcode, r.row_no
            on conflict (value, item_id) do update
                set variant_id = excluded.variant_id, package_id = excluded.package_id,
                    source = case when barcode.deleted then 'excel' else barcode.source end,
                    bound_at = case when barcode.deleted then now() else barcode.bound_at end,
                    deleted = false
                where (barcode.variant_id, barcode.package_id, barcode.deleted)
                      is distinct from (excluded.variant_id, excluded.package_id, false)
            returning (xmax = 0) as ins
            """, ct);
        report.Count("barcodes_new", bcNew);
        report.Count("barcodes_updated", bcUpd);

        await Exec(c, "analyze barcode", ct);

        // Штрихкод уже у другого товара — ошибка строки (перепривязка — позже, в панели).
        await using (var cmd = ImportSql.Command("""
            select distinct on (r.row_no) r.row_no, r.barcode, i2.code
            from stg_row r
            join barcode b on b.value = r.barcode and not b.deleted
            join item i2 on i2.id = b.item_id
            where i2.source <> 'excel' or i2.ext_id is distinct from r.code
            order by r.row_no, i2.id
            """, c))
        await using (var rd = await cmd.ExecuteReaderAsync(ct))
        {
            while (await rd.ReadAsync(ct)) report.Error(rd.GetInt32(0), "err.barcode_taken", rd.GetString(1), rd.GetString(2));
        }

        if (options.DeleteMissing)
        {
            await using var cmd = ImportSql.Command("""
                with gone as (
                    update item set deleted = true
                    where source = 'excel' and not deleted and not exists (select 1 from stg_head h where h.code = item.ext_id)
                    returning id),
                bc as (update barcode set deleted = true where not deleted and item_id in (select id from gone) returning 1)
                select (select count(*) from gone)::int, (select count(*) from bc)::int
                """, c);
            await using var rd = await cmd.ExecuteReaderAsync(ct);
            await rd.ReadAsync(ct);
            report.Count("items_deleted", rd.GetInt32(0));
            report.Count("barcodes_deleted", rd.GetInt32(1));
        }
        report.ApplyMs = System.Diagnostics.Stopwatch.GetElapsedTime(started).TotalMilliseconds;
    }

    /// <summary>
    /// Код товара для строк без кода. Штрихкод уже в справочнике — его товар (повторная загрузка и новое название не создают
    /// двойников). Иначе код = штрихкод: разные товары с одинаковым названием не сливаются. Строка с коэффициентом (короб × 12)
    /// — упаковка товара с тем же названием, в файле она может стоять и до, и после строки самого товара.
    /// </summary>
    private sealed class AutoCodes
    {
        private readonly Dictionary<string, string> _byBarcode = new(StringComparer.Ordinal);
        private readonly Dictionary<string, (string Code, bool HasBase)> _byName = new(StringComparer.OrdinalIgnoreCase);

        public static async Task<AutoCodes> LoadAsync(NpgsqlConnection c, CancellationToken ct)
        {
            var a = new AutoCodes();
            await using var cmd = ImportSql.Command("""
                select b.value, i.ext_id, i.name from barcode b join item i on i.id = b.item_id
                where i.source = 'excel' and i.ext_id is not null and not b.deleted and not i.deleted
                """, c);
            await using var r = await cmd.ExecuteReaderAsync(ct);
            while (await r.ReadAsync(ct))
            {
                a._byBarcode[r.GetString(0)] = r.GetString(1);
                a._byName.TryAdd(r.GetString(2), (r.GetString(1), true));
            }
            return a;
        }

        public string Code(string barcode, string? name, bool isPackage)
        {
            if (_byBarcode.TryGetValue(barcode, out var known)) return known;
            if (name == null) return barcode;
            if (_byName.TryGetValue(name, out var same) && (isPackage || !same.HasBase))
            {
                if (!isPackage) _byName[name] = (same.Code, true);
                return _byBarcode[barcode] = same.Code;
            }
            _byName[name] = (barcode, !isPackage);
            return _byBarcode[barcode] = barcode;
        }
    }

    private static string? Cut(string? s) => s == null ? null : s.Length <= MaxText ? s : s[..MaxText];

    internal static async Task WriteNullable(NpgsqlBinaryImporter w, string? s, CancellationToken ct)
    {
        if (s == null) await w.WriteNullAsync(ct);
        else await w.WriteAsync(s, NpgsqlDbType.Text, ct);
    }

    internal static async Task<int> Exec(NpgsqlConnection c, string sql, CancellationToken ct)
    {
        await using var cmd = ImportSql.Command(sql, c);
        return await cmd.ExecuteNonQueryAsync(ct);
    }

    /// <summary>insert … returning xmax = 0: сколько строк вставлено и сколько обновлено.</summary>
    internal static async Task<(int Inserted, int Updated)> CountInserted(NpgsqlConnection c, string sql, CancellationToken ct)
    {
        await using var cmd = ImportSql.Command($"with x as ({sql}) select count(*) filter (where x.ins)::int, count(*) filter (where not x.ins)::int from x", c);
        await using var rd = await cmd.ExecuteReaderAsync(ct);
        await rd.ReadAsync(ct);
        return (rd.GetInt32(0), rd.GetInt32(1));
    }
}
