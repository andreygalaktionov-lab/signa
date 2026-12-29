using Npgsql;
using SpreadCheetah;
using Signa.Exchange.Codes;
using Signa.Exchange.Excel;
using Signa.Exchange.Import;

namespace Signa.Exchange.Export;

/// <summary>Пустые шаблоны Товары.xlsx и Задания.xlsx на языке панели (contracts/excel-v1.md §1–2).</summary>
public static class Templates
{
    public static string FileName(ImportKind kind, string lang) =>
        ExchangeText.Get(kind == ImportKind.Items ? "file.items" : "file.tasks", lang) + ".xlsx";

    public static async Task WriteAsync(ImportKind kind, string lang, Stream output, CancellationToken ct = default)
    {
        var layout = kind == ImportKind.Items ? FileLayout.Items : FileLayout.Tasks;
        await using var wb = await Workbook.CreateAsync(output, ct);
        // Образец товаров — только нужное; остальные колонки (contracts/excel-v1.md §1) служба по-прежнему понимает.
        var shown = kind == ImportKind.Items ? ItemColumns.Select(layout.Column) : layout.Columns;
        var cols = shown.Select(c => new Col(ExchangeText.Get(c.TextKey, lang), Width(c.Key), Text(c.Key), c.Key)).ToList();
        await wb.SheetAsync(ExchangeText.Get(kind == ImportKind.Items ? "sheet.items" : "sheet.tasks", lang), cols, keyRow: true, ct);
        await wb.FinishAsync(ct);
    }

    public static readonly string[] ItemColumns = ["barcode", "name", "package", "factor"];

    internal static double Width(string key) => key switch
    {
        "name" => 40,
        "barcode" => 20,
        "code" or "article" or "number" or "warehouse" or "counterparty" => 16,
        _ => 13,
    };

    internal static bool Text(string key) => key is "code" or "article" or "barcode" or "number";
}

/// <summary>Результат_&lt;номер&gt;_&lt;дата&gt;.xlsx (contracts/excel-v1.md §3). Выгрузка не меняет задание; пишется только журнал выгрузок.</summary>
public static class TaskResultExport
{
    public sealed record TaskHead(long Id, string Kind, string Number, DateOnly? Date, string Status, string? Warehouse, string? Counterparty,
        string? Executors, DateTime? Started, DateTime? Finished, DateTime? LastExport);

    public static async Task<TaskHead?> HeadAsync(NpgsqlConnection c, long taskId, CancellationToken ct)
    {
        await using var cmd = new NpgsqlCommand("""
            select t.id, t.kind, t.number, t.doc_date, t.status, w.name, t.counterparty,
                   (select string_agg(distinct u.name, ', ') from task_executor x join app_user u on u.id = x.user_id where x.task_id = t.id),
                   (select min(x.taken_at) from task_executor x where x.task_id = t.id),
                   t.finished_at,
                   (select max(e.at) from export_log e where e.task_id = t.id and e.kind = 'task_result')
            from task t left join warehouse w on w.id = t.warehouse_id
            where t.id = $1
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = taskId });
        await using var r = await cmd.ExecuteReaderAsync(ct);
        if (!await r.ReadAsync(ct)) return null;
        return new TaskHead(r.GetInt64(0), r.GetString(1), r.GetString(2),
            r.IsDBNull(3) ? null : r.GetFieldValue<DateOnly>(3), r.GetString(4),
            r.IsDBNull(5) ? null : r.GetString(5), r.IsDBNull(6) ? null : r.GetString(6), r.IsDBNull(7) ? null : r.GetString(7),
            r.IsDBNull(8) ? null : r.GetDateTime(8), r.IsDBNull(9) ? null : r.GetDateTime(9), r.IsDBNull(10) ? null : r.GetDateTime(10));
    }

    public static string FileName(TaskHead h, string lang)
    {
        var number = new string(h.Number.Select(ch => Path.GetInvalidFileNameChars().Contains(ch) ? '_' : ch).ToArray());
        var date = (h.Date ?? DateOnly.FromDateTime(DateTime.Now)).ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
        return $"{ExchangeText.Get("file.result", lang)}_{number}_{date}.xlsx";
    }

    public static async Task WriteAsync(NpgsqlDataSource ds, TaskHead h, string lang, Stream output, CancellationToken ct = default)
    {
        string T(string k) => ExchangeText.Get(k, lang);
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var wb = await Workbook.CreateAsync(output, ct);
        wb.Zone = await Signa.Data.WarehouseTime.LoadAsync(c, ct);
        // 1. Итог
        var rows = h.Kind == "collect" ? await CollectedSheetAsync(wb, c, h.Id, lang, ct) : await SummarySheetAsync(wb, c, h.Id, lang, ct);

        // 2. Сканы
        await wb.SheetAsync(T("sheet.scans"),
        [
            new(T("col.time"), 19), new(T("col.user"), 20), new(T("col.device"), 16), new(T("col.scanned_code"), 40, true),
            new(T("col.qty"), 11), new(T("col.event"), 16),
        ], keyRow: false, ct);
        await using (var cmd = new NpgsqlCommand("""
            select coalesce(e.device_time, e.received_at), u.name, d.name, coalesce(e.marking_code, e.raw), e.qty, e.kind, e.undone
            from scan_event e
            left join app_user u on u.id = e.user_id
            left join device d on d.id = e.device_id
            where e.task_id = $1 and e.reject is null
            order by e.received_at, e.id
            """, c))
        {
            cmd.Parameters.Add(new NpgsqlParameter { Value = h.Id });
            await using var r = await cmd.ExecuteReaderAsync(ct);
            while (await r.ReadAsync(ct))
            {
                var ev = r.GetBoolean(6) && r.GetString(5) == "scan" ? "event.undone" : "event." + r.GetString(5);
                await wb.RowAsync(
                [
                    wb.Dt(r.GetDateTime(0)), wb.S(Str(r, 1)), wb.S(Str(r, 2)), wb.T(Printable(r.GetString(3))), wb.N(r.GetDecimal(4)), wb.S(T(ev)),
                ], ct);
            }
        }

        // 3. Коды маркировки (для передачи в ASL Belgisi): только действующие сканы.
        await wb.SheetAsync(T("sheet.marking"),
            [new(T("col.gtin"), 16, true), new(T("col.serial"), 18, true), new(T("col.marking_code"), 90, true)], keyRow: false, ct);
        await using (var cmd = new NpgsqlCommand("""
            select e.marking_code from scan_event e
            where e.task_id = $1 and e.marking_code is not null and e.kind = 'scan' and not e.undone and e.reject is null
            order by e.id
            """, c))
        {
            cmd.Parameters.Add(new NpgsqlParameter { Value = h.Id });
            await using var r = await cmd.ExecuteReaderAsync(ct);
            while (await r.ReadAsync(ct))
            {
                var code = r.GetString(0);
                var parsed = BarcodeValidator.Check(code, Symbology.DataMatrix, gs1Flag: true);
                await wb.RowAsync([wb.T(parsed.Gtin), wb.T(parsed.Serial), wb.T(Printable(code))], ct);
            }
        }

        // 4. Задание
        await wb.SheetAsync(T("sheet.task"), [new(T("col.field"), 22), new(T("col.value"), 50)], keyRow: false, ct);
        (string, Cell)[] fields =
        [
            (T("field.kind"), wb.S(T("kind." + h.Kind))),
            (T("field.number"), wb.T(h.Number)),
            (T("field.date"), wb.D(h.Date)),
            (T("field.warehouse"), wb.S(h.Warehouse)),
            (T("field.counterparty"), wb.S(h.Counterparty)),
            (T("field.status"), wb.S(T("status." + h.Status))),
            (T("field.executors"), wb.S(h.Executors)),
            (T("field.started"), wb.Dt(h.Started)),
            (T("field.finished"), wb.Dt(h.Finished)),
            (T("field.exported"), wb.Dt(DateTime.UtcNow)),
        ];
        foreach (var (name, value) in fields) await wb.RowAsync([wb.S(name), value], ct);

        // 5. Штрихкоды без товара, отсканированные в этом задании (у сбора они — в «Итоге»).
        if (h.Kind != "collect") await UnknownSheetAsync(wb, c, h.Id, lang, ct);

        await wb.FinishAsync(ct);
        await LogAsync(c, "task_result", h.Id, rows, ct);
    }

    private static async Task<int> SummarySheetAsync(Workbook wb, NpgsqlConnection c, long taskId, string lang, CancellationToken ct)
    {
        string T(string k) => ExchangeText.Get(k, lang);
        var rows = 0;
        await wb.SheetAsync(T("sheet.summary"),
        [
            new(T("col.code"), 16, true), new(T("col.article"), 14, true), new(T("col.name"), 40), new(T("col.variant"), 16),
            new(T("col.package"), 12), new(T("col.plan_result"), 11), new(T("col.fact"), 11), new(T("col.diff"), 13),
            new(T("col.line_status"), 18),
        ], keyRow: false, ct);
        await using (var cmd = new NpgsqlCommand("""
            select i.code, i.article, i.name, v.name, coalesce(p.name, i.unit_name), l.plan, l.fact, l.removed,
                   bool_or(l.plan is not null) over () as has_plan
            from task_line l
            join item i on i.id = l.item_id
            left join item_variant v on v.id = l.variant_id
            left join package p on p.id = l.package_id
            where l.task_id = $1
            order by l.line_no
            """, c))
        {
            cmd.Parameters.Add(new NpgsqlParameter { Value = taskId });
            await using var r = await cmd.ExecuteReaderAsync(ct);
            while (await r.ReadAsync(ct))
            {
                decimal? plan = r.IsDBNull(5) ? null : r.GetDecimal(5);
                var fact = r.GetDecimal(6);
                var status = r.GetBoolean(7) ? "line.removed"
                    : plan == null ? (r.GetBoolean(8) ? "line.extra" : "line.counted")
                    : fact == plan ? "line.done" : fact < plan ? "line.short" : "line.over";
                await wb.RowAsync(
                [
                    wb.T(r.GetString(0)), wb.T(Str(r, 1)), wb.S(r.GetString(2)), wb.S(Str(r, 3)), wb.S(Str(r, 4)),
                    wb.N(plan), wb.N(fact), wb.N(plan == null ? null : fact - plan), wb.S(T(status)),
                ], ct);
                rows++;
            }
        }
        return rows;
    }

    /// <summary>
    /// «Итог» сбора штрихкодов: строка на штрихкод — товар, количество; без товара — в конце. Штрихкод — тот, что уходит в
    /// справочник (для кода маркировки — штрихкод товара, а не код пачки). Количество — в единицах штрихкода (короб = 1).
    /// </summary>
    private static async Task<int> CollectedSheetAsync(Workbook wb, NpgsqlConnection c, long taskId, string lang, CancellationToken ct)
    {
        string T(string k) => ExchangeText.Get(k, lang);
        await wb.SheetAsync(T("sheet.summary"),
        [
            new(T("col.code"), 16, true), new(T("col.article"), 14, true), new(T("col.name"), 40), new(T("col.package"), 12),
            new(T("col.barcode"), 24, true), new(T("col.qty"), 11), new(T("col.line_status"), 18),
        ], keyRow: false, ct);
        var rows = new Dictionary<string, (string? Code, string? Article, string? Name, string? Package, decimal Qty)>();
        await using (var cmd = new NpgsqlCommand("""
            select e.raw, e.code_type, e.qty, i.code, i.article, i.name, coalesce(p.name, i.unit_name)
            from scan_event e
            left join item i on i.id = e.item_id
            left join package p on p.id = e.package_id
            where e.task_id = $1 and e.kind = 'scan' and not e.undone and e.reject is null
            order by e.id
            """, c))
        {
            cmd.Parameters.Add(new NpgsqlParameter { Value = taskId });
            await using var r = await cmd.ExecuteReaderAsync(ct);
            while (await r.ReadAsync(ct))
            {
                var raw = r.GetString(0);
                var value = BarcodeValidator.Check(raw, Symbologies.Parse(Str(r, 1))).Value ?? Printable(raw);
                rows.TryGetValue(value, out var old);
                // Товар мог появиться в справочнике посреди сбора — берётся последний известный.
                rows[value] = r.IsDBNull(3)
                    ? old with { Qty = old.Qty + r.GetDecimal(2) }
                    : (r.GetString(3), Str(r, 4), r.GetString(5), Str(r, 6), old.Qty + r.GetDecimal(2));
            }
        }
        foreach (var (value, x) in rows.OrderBy(x => x.Value.Code == null))
        {
            await wb.RowAsync(
            [
                wb.T(x.Code), wb.T(x.Article), wb.S(x.Name), wb.S(x.Package), wb.T(value), wb.N(x.Qty),
                wb.S(T(x.Code == null ? "sheet.unknown" : "line.counted")),
            ], ct);
        }
        return rows.Count;
    }

    internal static async Task UnknownSheetAsync(Workbook wb, NpgsqlConnection c, long? taskId, string lang, CancellationToken ct)
    {
        string T(string k) => ExchangeText.Get(k, lang);
        await wb.SheetAsync(T("sheet.unknown"),
        [
            new(T("col.barcode"), 24, true), new(T("col.code_type"), 12), new(T("col.scan_count"), 10), new(T("col.first_at"), 19),
            new(T("col.last_at"), 19), new(T("col.user"), 20), new(T("col.device"), 16),
        ], keyRow: false, ct);
        await using var cmd = new NpgsqlCommand("""
            select ub.value, ub.code_type, ub.scan_count, ub.first_at, ub.last_at, u.name, d.name
            from unknown_barcode ub
            left join app_user u on u.id = ub.first_user_id
            left join device d on d.id = ub.first_device_id
            where ub.task_id is not distinct from $1 and ub.item_id is null
            order by ub.first_at, ub.id
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)taskId ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Bigint });
        await using var r = await cmd.ExecuteReaderAsync(ct);
        while (await r.ReadAsync(ct))
        {
            await wb.RowAsync(
            [
                wb.T(r.GetString(0)), wb.S(Str(r, 1)), new Cell(r.GetInt32(2)), wb.Dt(r.GetDateTime(3)), wb.Dt(r.GetDateTime(4)),
                wb.S(Str(r, 5)), wb.S(Str(r, 6)),
            ], ct);
        }
    }

    internal static async Task LogAsync(NpgsqlConnection c, string kind, long? taskId, int rows, CancellationToken ct)
    {
        await using var cmd = new NpgsqlCommand("insert into export_log (kind, task_id, rows) values ($1, $2, $3)", c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = kind });
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)taskId ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Bigint });
        cmd.Parameters.Add(new NpgsqlParameter { Value = rows });
        await cmd.ExecuteNonQueryAsync(ct);
    }

    internal static string? Str(NpgsqlDataReader r, int i) => r.IsDBNull(i) ? null : r.GetString(i);

    /// <summary>GS в ячейке Excel не виден и ломает XML-просмотрщики: показываем как «⟨GS⟩» не меняя остальное.</summary>
    internal static string Printable(string code) => code.Replace("\u001D", "⟨GS⟩");
}

/// <summary>Штрихкоды.xlsx (contracts/excel-v1.md §4): привязанные с ТСД — в формате справочника (можно загрузить обратно), и «без товара».</summary>
public static class BarcodesExport
{
    public static string FileName(string lang) =>
        $"{ExchangeText.Get("file.barcodes", lang)}_{DateTime.Now.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture)}.xlsx";

    public static async Task WriteAsync(NpgsqlDataSource ds, string lang, Stream output, CancellationToken ct = default)
    {
        string T(string k) => ExchangeText.Get(k, lang);
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var wb = await Workbook.CreateAsync(output, ct);
        wb.Zone = await Signa.Data.WarehouseTime.LoadAsync(c, ct);

        var cols = FileLayout.Items.Columns
            .Select(col => new Col(T(col.TextKey), Templates.Width(col.Key), Templates.Text(col.Key), col.Key))
            .Concat([new Col(T("col.bound_by"), 20), new Col(T("col.bound_at"), 19), new Col(T("col.device"), 16)])
            .ToList();
        await wb.SheetAsync(T("sheet.barcodes"), cols, keyRow: true, ct);
        var rows = 0;
        await using (var cmd = new NpgsqlCommand("""
            select i.code, i.article, i.name, v.name, p.name, p.factor, b.value, i.uses_marking, u.name, b.bound_at, d.name
            from barcode b
            join item i on i.id = b.item_id
            left join item_variant v on v.id = b.variant_id
            left join package p on p.id = b.package_id
            left join app_user u on u.id = b.bound_user_id
            left join device d on d.id = b.bound_device_id
            where b.source = 'tsd' and not b.deleted
            order by b.bound_at, b.id
            """, c))
        await using (var r = await cmd.ExecuteReaderAsync(ct))
        {
            while (await r.ReadAsync(ct))
            {
                await wb.RowAsync(
                [
                    wb.T(r.GetString(0)), wb.T(TaskResultExport.Str(r, 1)), wb.S(r.GetString(2)), wb.S(TaskResultExport.Str(r, 3)),
                    wb.S(TaskResultExport.Str(r, 4)), wb.N(r.IsDBNull(5) ? null : r.GetDecimal(5)), wb.T(r.GetString(6)),
                    wb.S(T(r.GetBoolean(7) ? "yes" : "no")), wb.S(TaskResultExport.Str(r, 8)), wb.Dt(r.GetDateTime(9)),
                    wb.S(TaskResultExport.Str(r, 10)),
                ], ct);
                rows++;
            }
        }
        await TaskResultExport.UnknownSheetAsync(wb, c, null, lang, ct);
        await wb.FinishAsync(ct);
        await TaskResultExport.LogAsync(c, "barcodes", null, rows, ct);
    }
}

/// <summary>«Скачать файл с пометками» (contracts/excel-v1.md §5): строки исходного файла и колонка «Ошибка».</summary>
public static class MarkedFile
{
    public static async Task WriteAsync(StoredFile file, ImportKind kind, ImportReport report, string lang, Stream output, CancellationToken ct = default)
    {
        var layout = kind == ImportKind.Items ? FileLayout.Items : FileLayout.Tasks;
        var byRow = report.Errors.GroupBy(e => e.Row).ToDictionary(g => g.Key, g => string.Join("; ", g.Select(e => e.Text(lang))));
        using var reader = TableReader.Open(file.Path, layout, lang);
        var width = reader.HeaderCells.Count;
        await using var wb = await Workbook.CreateAsync(output, ct);
        var cols = new List<Col> { new(ExchangeText.Get("col.error", lang), 50), new(ExchangeText.Get("col.row", lang), 8) };
        cols.AddRange(reader.HeaderCells.Select(h => new Col(h ?? "", 16, true)));
        await wb.SheetAsync(ExchangeText.Get(kind == ImportKind.Items ? "sheet.items" : "sheet.tasks", lang), cols, keyRow: false, ct);
        foreach (var r in reader.Rows(layout))
        {
            var cells = new Cell[width + 2];
            cells[0] = new Cell(byRow.GetValueOrDefault(r.Number));
            cells[1] = new Cell(r.Number);
            for (var i = 0; i < width; i++) cells[i + 2] = wb.T(i < r.Cells.Length ? r.Cells[i] : null);
            await wb.RowAsync(cells, ct);
        }
        await wb.FinishAsync(ct);
    }
}
