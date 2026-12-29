using System.Text;
using Dapper;
using Npgsql;
using Signa.Exchange;
using Signa.Exchange.Excel;
using Signa.Exchange.Export;
using Signa.Exchange.Import;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Загрузка Товары.xlsx и Задания.xlsx (contracts/excel-v1.md): распознавание колонок, ошибки строк, предпросмотр, идемпотентность.</summary>
[Collection(PgCollection.Name)]
public sealed class ExcelImportTests(PostgresFixture pg) : IDisposable
{
    private readonly string _dir = TestPaths.NewTempDir("xl");

    public void Dispose() => TestPaths.TryDelete(_dir);

    private ImportService Service(NpgsqlDataSource ds) => new(ds, Path.Combine(_dir, "inbox"));

    private static async Task<StoredFile> StoreAsync(ImportService s, string path)
    {
        await using var f = File.OpenRead(path);
        return await s.StoreAsync(f, Path.GetFileName(path));
    }

    private static readonly ImportOptions Ru = new() { Lang = "ru" };

    [Fact]
    public async Task Items_preview_changes_nothing_commit_applies_and_same_file_twice_is_a_noop()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        // Заголовки по-узбекски, колонки переставлены, лишняя колонка «Izoh» игнорируется.
        var path = await Xlsx.WriteAsync(_dir, "tovarlar.xlsx",
        [
            ["Shtrixkod", "Izoh", "Nomi", "Kod", "Qadoq", "Koeffitsiyent", "Markirovkalanadi", "Artikul"],
            ["4780000005019", "x", "Sok Bahor 1 l", "00-0501", null, null, "ha", "A-17"],
            ["14780000005016", null, "Sok Bahor 1 l", "00-0501", "quti", "12", null, null],
            ["4601234567893", null, "Choy", "00-0502", "dona", "1", "yoʻq", null],
            ["4601234567890", null, "Non", "00-0503", null, null, null, null],          // неверная контрольная цифра
            ["https://bahor.uz", null, "Suv", "00-0504", null, null, null, null],       // ссылка
            [null, null, null, "00-0505", null, null, null, null],                      // нет наименования
            ["4780000005019", null, "Choy", "00-0502", null, null, null, null],         // штрихкод уже в файле у 00-0501
            ["2212345012343", null, "Kolbasa", "00-0506", null, null, null, null],      // внутренний код магазина: предупреждение
        ]);
        var file = await StoreAsync(svc, path);

        var preview = await svc.PreviewAsync(ImportKind.Items, file, Ru);
        Assert.Null(preview.FileError);
        Assert.Equal(8, preview.Rows);
        Assert.Equal(5, preview.Counts["items_new"]); // 0501, 0502, 0503, 0504, 0506
        Assert.Equal(4, preview.Counts["barcodes_new"]);
        Assert.Equal(1, preview.Counts["packages_new"]);
        Assert.Equal(1, preview.Warnings);
        Assert.Equal([5, 6, 7, 8], preview.Errors.Select(e => e.Row).Order());
        Assert.Contains(preview.Errors, e => e.Row == 5 && e.Text("ru").Contains("контрольная цифра"));
        Assert.Contains(preview.Errors, e => e.Row == 6 && e.Text("uz").Contains("havola"));
        Assert.Contains(preview.Errors, e => e.Row == 8 && e.Text("en") == "barcode 4780000005019 is already given for item 00-0501 in row 2");
        Assert.True(preview.CanCommit);
        await using (var c = await ds.OpenConnectionAsync())
            Assert.Equal(0L, await c.ExecuteScalarAsync<long>("select count(*) from item"));

        var commit = await svc.CommitAsync(ImportKind.Items, file, Ru);
        Assert.True(commit.Committed);
        Assert.Equal(preview.Counts, commit.Counts);
        await using (var c = await ds.OpenConnectionAsync())
        {
            var item = await c.QuerySingleAsync<(string Name, string Article, bool Marking)>(
                "select name, article, uses_marking from item where code = '00-0501'");
            Assert.Equal(("Sok Bahor 1 l", "A-17", true), item);
            Assert.Equal("dona", await c.ExecuteScalarAsync<string>("select unit_name from item where code = '00-0502'"));
            var box = await c.QuerySingleAsync<(string, decimal)>(
                "select p.name, p.factor from barcode b join package p on p.id = b.package_id where b.value = '14780000005016'");
            Assert.Equal(("quti", 12m), box);
            Assert.Equal(1L, await c.ExecuteScalarAsync<long>("select count(*) from inbox_batch where kind = 'excel_items'"));
        }

        var again = await svc.CommitAsync(ImportKind.Items, file, Ru);
        Assert.True(again.AlreadyLoaded);
        Assert.False(again.Committed);
        var againPreview = await svc.PreviewAsync(ImportKind.Items, file, Ru);
        Assert.True(againPreview.AlreadyLoaded);
        Assert.False(againPreview.CanCommit);
    }

    [Fact]
    public async Task Items_merge_by_code_updates_changed_only_and_reports_barcode_of_another_item()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        await using (var c = await ds.OpenConnectionAsync())
        {
            var other = await c.ExecuteScalarAsync<long>("insert into item (code, name) values ('TSD-1', 'С ТСД') returning id");
            await c.ExecuteAsync("insert into barcode (value, item_id, source) values ('4601234567893', @other, 'tsd')", new { other });
        }
        var v1 = await Xlsx.WriteAsync(_dir, "v1.xlsx",
        [
            ["Код", "Наименование", "Штрихкод"],
            ["A", "Товар А", "4780000005019"],
            ["B", "Товар Б", null],
        ]);
        Assert.True((await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, v1), Ru)).Committed);

        var v2 = await Xlsx.WriteAsync(_dir, "v2.xlsx",
        [
            ["Code", "Name", "Barcode"],
            ["A", "Товар А", "4780000005019"],
            ["B", "Товар Б (новое имя)", "4601234567893"], // штрихкод уже у товара с ТСД
            ["C", "Товар В", null],
        ]);
        var r = await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, v2), Ru);
        Assert.True(r.Committed);
        Assert.Equal((1, 1, 1), (r.Counts["items_new"], r.Counts["items_updated"], r.Counts["items_unchanged"]));
        var e = Assert.Single(r.Errors);
        Assert.Equal((3, "штрихкод 4601234567893 уже у товара TSD-1"), (e.Row, e.Text("ru")));
        await using var c2 = await ds.OpenConnectionAsync();
        Assert.Equal("TSD-1", await c2.ExecuteScalarAsync<string>(
            "select i.code from barcode b join item i on i.id = b.item_id where b.value = '4601234567893'"));
        Assert.Equal("Товар Б (новое имя)", await c2.ExecuteScalarAsync<string>("select name from item where code = 'B'"));
    }

    [Fact]
    public async Task Simple_file_with_barcode_and_name_only_needs_no_code()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        var v1 = await Xlsx.WriteAsync(_dir, "s1.xlsx",
        [
            ["Наименование", "Штрихкод", "Упаковка", "Коэффициент"],
            ["Сок 1 л", "14780000005016", "короб", "12"], // упаковка раньше товара
            ["Сок 1 л", "4780000005019", null, null],
            ["Сахар", "4601234567893", "кг", null],
            ["Футболка", "46087652", null, null],
            ["Футболка", "SHOP-0001", null, null],        // другой товар с тем же названием — не сливается
            ["Без кода", null, null, null],
        ]);
        var r1 = await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, v1), Ru);
        Assert.Equal((4, 5), (r1.Counts["items_new"], r1.Counts["barcodes_new"]));
        Assert.Equal((7, "нужен код товара или штрихкод"), (r1.Errors.Single().Row, r1.Errors.Single().Text("ru")));
        await using var c = await ds.OpenConnectionAsync();
        Assert.Equal(12m, await c.ExecuteScalarAsync<decimal>("""
            select p.factor from barcode b join package p on p.id = b.package_id
            where b.value = '14780000005016' and b.item_id = (select item_id from barcode where value = '4780000005019')
            """));

        // Порядок колонок другой, название исправлено: тот же товар, двойника нет.
        var v2 = await Xlsx.WriteAsync(_dir, "s2.xlsx", [["Штрихкод", "Наименование"], ["4780000005019", "Сок яблочный 1 л"]]);
        var r2 = await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, v2), Ru);
        Assert.Empty(r2.Errors);
        Assert.Equal((0, 1), (r2.Counts["items_new"], r2.Counts["items_updated"]));
    }

    public static TheoryData<string, string?[][], string[]> Headerless => new()
    {
        { "штрихкод, наименование", [["4780000005019", "Сок 1 л"], ["4601234567893", "Сахар"]], ["barcode=0", "name=1"] },
        { "наименование, штрихкод", [["Сок 1 л", "4780000005019"], ["Сахар", "4601234567893"]], ["barcode=1", "name=0"] },
        { "с номером, внутренним кодом, единицей и ценой",
            [["1", "00000501", "Сок 1 л", "шт", "4780000005019", "12500"], ["2", "00000502", "Сахар", "кг", "4601234567893", "9000"]],
            ["barcode=4", "name=2", "package=3"] },
        { "незнакомый заголовок и название отчёта", [["Прайс-лист", null], ["Полоска", "Описание"], ["4780000005019", "Сок 1 л"], ["4601234567893", "Сахар"]], ["barcode=0", "name=1"] },
        { "первый товар без штрихкода", [["Пакет", null], ["Сок 1 л", "4780000005019"], ["Сахар", "4601234567893"]], ["barcode=1", "name=0"] },
    };

    [Theory]
    [MemberData(nameof(Headerless))]
    public async Task Items_file_without_header_row_is_understood_by_content(string what, string?[][] rows, string[] expected)
    {
        var path = await Xlsx.WriteAsync(_dir, "nohead.xlsx", rows);
        using var reader = TableReader.Open(path, FileLayout.Items, "ru");
        Assert.True(reader.Guessed, what);
        Assert.Equal(expected, reader.Map.OrderBy(kv => kv.Key, StringComparer.Ordinal).Select(kv => kv.Key + "=" + kv.Value));
        var names = reader.Rows(FileLayout.Items).Select(r => r["name"]).ToList();
        Assert.Contains("Сок 1 л", names);
        Assert.DoesNotContain("Описание", names);
        Assert.Equal(what.StartsWith("первый товар", StringComparison.Ordinal) ? 3 : 2, names.Count);
    }

    [Fact]
    public async Task Headerless_file_loads_measured_unit_and_shows_sample_but_text_without_barcodes_is_rejected()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        var path = await Xlsx.WriteAsync(_dir, "nohead2.xlsx", [["4601234567893", "Сахар", "кг"], ["4780000005019", "Сок 1 л", "шт"]]);
        var file = await StoreAsync(svc, path);
        var preview = await svc.PreviewAsync(ImportKind.Items, file, Ru);
        Assert.True(preview.Guessed && preview.CanCommit);
        Assert.Equal(["name", "package", "barcode"], preview.SampleColumns);
        Assert.Equal("Сахар|кг|4601234567893", string.Join("|", preview.Sample[0]));
        Assert.True((await svc.CommitAsync(ImportKind.Items, file, Ru)).Committed);
        await using var c = await ds.OpenConnectionAsync();
        Assert.Equal("кг", await c.ExecuteScalarAsync<string>("select unit_name from item where name = 'Сахар'"));
        Assert.Equal(0L, await c.ExecuteScalarAsync<long>("select count(*) from package"));

        var csv = Path.Combine(_dir, "nohead.csv");
        await File.WriteAllTextAsync(csv, "4780000005019;Сок 1 л\n4601234567893;Сахар\n");
        using (var reader = TableReader.Open(csv, FileLayout.Items, "ru")) Assert.Equal(2, reader.Rows(FileLayout.Items).Count());

        var text = await Xlsx.WriteAsync(_dir, "text.xlsx", [["Привет", "Мир"], ["Ещё", "Текст"]]);
        Assert.Equal("err.no_header", (await svc.PreviewAsync(ImportKind.Items, await StoreAsync(svc, text), Ru)).FileError!.Value.Key);
    }

    [Fact]
    public async Task Delete_missing_marks_items_and_barcodes_deleted_only_when_asked()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        var v1 = await Xlsx.WriteAsync(_dir, "a.xlsx", [["Код", "Наименование", "Штрихкод"], ["A", "А", "4780000005019"], ["B", "Б", "4601234567893"]]);
        await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, v1), Ru);
        var v2 = await Xlsx.WriteAsync(_dir, "b.xlsx", [["Код", "Наименование"], ["A", "А"]]);
        var keep = await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, v2), Ru);
        Assert.False(keep.Counts.ContainsKey("items_deleted"));

        var v3 = await Xlsx.WriteAsync(_dir, "c.xlsx", [["Код", "Наименование"], ["A", "А"], [null, null], ["A", null]]);
        var del = await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, v3), Ru with { DeleteMissing = true });
        Assert.Equal((1, 1), (del.Counts["items_deleted"], del.Counts["barcodes_deleted"]));
        await using var c = await ds.OpenConnectionAsync();
        Assert.True(await c.ExecuteScalarAsync<bool>("select deleted from item where code = 'B'"));
        Assert.False(await c.ExecuteScalarAsync<bool>("select deleted from barcode where value = '4780000005019'"));
    }

    [Theory]
    [InlineData("ru")]
    [InlineData("uz")]
    [InlineData("en")]
    public async Task Template_is_recognized_back_in_every_language(string lang)
    {
        foreach (var kind in new[] { ImportKind.Items, ImportKind.Tasks })
        {
            using var ms = new MemoryStream();
            await Templates.WriteAsync(kind, lang, ms);
            var path = Path.Combine(_dir, $"{kind}-{lang}.xlsx");
            await File.WriteAllBytesAsync(path, ms.ToArray());
            var layout = kind == ImportKind.Items ? FileLayout.Items : FileLayout.Tasks;
            using var reader = TableReader.Open(path, layout, lang);
            Assert.Equal(1, reader.HeaderRow);
            Assert.Equal(kind == ImportKind.Items ? Templates.ItemColumns.Length : layout.Columns.Count, reader.Map.Count);
            Assert.Empty(reader.Rows(layout)); // скрытая строка-ключ — не данные
            Assert.Contains(ExchangeText.Get(kind == ImportKind.Items ? "sheet.items" : "sheet.tasks", lang), Xlsx.Read(ms.ToArray()).Keys);
        }
    }

    [Fact]
    public async Task Key_row_finds_columns_when_headers_were_renamed_and_header_may_be_below_a_title()
    {
        var path = await Xlsx.WriteAsync(_dir, "renamed.xlsx",
        [
            ["Остатки на 21.12.2026"],
            [],
            ["Код", "Наименование", "Мой штрихкод"],
            ["code", "name", "barcode"],
            ["A", "А", "4780000005019"],
        ], hiddenRow: 4);
        using var reader = TableReader.Open(path, FileLayout.Items, "ru");
        Assert.Equal(3, reader.HeaderRow);
        var row = Assert.Single(reader.Rows(FileLayout.Items));
        Assert.Equal((5, "4780000005019"), (row.Number, row["barcode"]));
    }

    [Fact]
    public async Task Csv_in_cp1251_with_semicolons_and_numbers_stored_as_numbers_in_xlsx()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        var csv = Xlsx.WriteCsv(_dir, "товары.csv", [["Код", "Наименование", "Штрихкод"], ["Ж-1", "Жёлтый чай", "4780000005019"]], Encoding.GetEncoding(1251));
        var r = await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, csv), Ru);
        Assert.True(r.Committed, r.FileError?.Text("ru"));
        await using var c = await ds.OpenConnectionAsync();
        Assert.Equal("Жёлтый чай", await c.ExecuteScalarAsync<string>("select name from item where code = 'Ж-1'"));

        // Штрихкод, сохранённый в Excel числом, читается без «4.78E+12».
        var path = Path.Combine(_dir, "numbers.xlsx");
        await using (var f = File.Create(path))
        await using (var s = await SpreadCheetah.Spreadsheet.CreateNewAsync(f))
        {
            await s.StartWorksheetAsync("Лист1");
            await s.AddRowAsync([new SpreadCheetah.Cell("Код"), new SpreadCheetah.Cell("Наименование"), new SpreadCheetah.Cell("Штрихкод"), new SpreadCheetah.Cell("Коэффициент"), new SpreadCheetah.Cell("Упаковка")]);
            await s.AddRowAsync([new SpreadCheetah.Cell(501), new SpreadCheetah.Cell("Сок"), new SpreadCheetah.Cell(4601234567893L), new SpreadCheetah.Cell(6.5), new SpreadCheetah.Cell("блок")]);
            await s.FinishAsync();
        }
        using var reader = TableReader.Open(path, FileLayout.Items, "ru");
        var row = Assert.Single(reader.Rows(FileLayout.Items));
        Assert.Equal(("501", "4601234567893", "6.5"), (row["code"], row["barcode"], row["factor"]));
    }

    [Fact]
    public async Task File_without_required_columns_is_rejected_with_a_hint()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        var path = await Xlsx.WriteAsync(_dir, "bad.xlsx", [["Что-то", "Ещё"], ["1", "2"]]);
        var r = await svc.PreviewAsync(ImportKind.Tasks, await StoreAsync(svc, path), Ru);
        Assert.NotNull(r.FileError);
        Assert.Equal("Не найдена строка заголовков. Нужны колонки: «Операция», «Номер», «Код товара» / «Штрихкод». Скачайте шаблон и перенесите данные в него.",
            r.FileError!.Value.Text("ru"));
        Assert.False(r.CanCommit);

        var garbage = Path.Combine(_dir, "garbage.xlsx");
        await File.WriteAllTextAsync(garbage, "not a zip");
        var g = await svc.PreviewAsync(ImportKind.Items, await StoreAsync(svc, garbage), Ru);
        Assert.Equal("err.file", g.FileError!.Value.Key);
    }

    [Fact]
    public async Task Tasks_import_creates_inventory_with_lines_and_reupload_follows_status_rules()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        var items = await Xlsx.WriteAsync(_dir, "items.xlsx",
        [
            ["Код", "Наименование", "Упаковка", "Коэффициент", "Штрихкод"],
            ["A", "Товар А", null, null, "4780000005019"],
            ["A", null, "короб", "12", "14780000005016"],
            ["B", "Товар Б", null, null, "4601234567893"],
        ]);
        await svc.CommitAsync(ImportKind.Items, await StoreAsync(svc, items), Ru);

        var v1 = await Xlsx.WriteAsync(_dir, "tasks1.xlsx",
        [
            ["Операция", "Номер", "Дата", "Склад", "Код товара", "Штрихкод", "Наименование", "Упаковка", "Количество"],
            ["Инвентаризация", "ИНВ-1", "21.12.2026", "Основной", "A", null, null, null, "10"],
            ["Инвентаризация", "ИНВ-1", null, null, null, "14780000005016", null, null, "2"],      // упаковка из штрихкода
            ["Inventarizatsiya", "ИНВ-1", null, null, null, "4601234567893", null, null, "5,5"],    // узбекское название операции
            ["Инвентаризация", "ИНВ-1", null, null, "NEW-1", null, "Новый товар", null, null],      // создаётся по наименованию
            ["Инвентаризация", "ИНВ-2", "2026-12-22", null, "B", null, null, null, null],          // без учётного количества
            ["Отгрузка", "ЗК-1", null, null, "A", null, null, null, "1"],                         // не в лайт-версии
            ["Инвентаризация", "ИНВ-1", null, null, "NOPE", null, null, null, "1"],               // товара нет
            ["Инвентаризация", "ИНВ-1", null, null, "A", null, null, "паллета", "1"],             // нет такой упаковки
            ["Инвентаризация", "ИНВ-1", "32.13.2026", null, "A", null, null, null, "1"],          // не дата
            ["Инвентаризация", "ИНВ-1", null, null, "A", null, null, null, "-3"],                 // отрицательное
        ]);
        var r1 = await svc.CommitAsync(ImportKind.Tasks, await StoreAsync(svc, v1), Ru);
        Assert.True(r1.Committed);
        Assert.Equal([7, 8, 9, 10, 11], r1.Errors.Select(e => e.Row));
        Assert.Contains("1С", r1.Errors[0].Text("ru"));
        Assert.Equal((2, 5, 1), (r1.Counts["tasks_new"], r1.Counts["lines_total"], r1.Counts["items_created"]));

        await using var c = await ds.OpenConnectionAsync();
        var inv1 = await c.QuerySingleAsync<(long Id, int Version, DateTime Date, string Wh, bool Multi)>(
            "select t.id, t.version, t.doc_date, w.name, t.multi_executor from task t join warehouse w on w.id = t.warehouse_id where number = 'ИНВ-1'");
        Assert.Equal((1, new DateTime(2026, 12, 21), "Основной", true), (inv1.Version, inv1.Date, inv1.Wh, inv1.Multi));
        Assert.Equal("Основной склад", await c.ExecuteScalarAsync<string>(
            "select w.name from task t join warehouse w on w.id = t.warehouse_id where number = 'ИНВ-2'"));
        var lines = (await c.QueryAsync<(string Code, string? Pkg, decimal? Plan)>("""
            select i.code, p.name, l.plan from task_line l join item i on i.id = l.item_id left join package p on p.id = l.package_id
            where l.task_id = @id order by l.line_no
            """, new { id = inv1.Id })).ToList();
        Assert.Equal([("A", null, 10m), ("A", "короб", 2m), ("B", null, 5.5m), ("NEW-1", null, null)], lines);

        // Задание взято в работу и отсканировано; новая версия файла: план A изменён, B убран, добавлен NEW-1 с количеством.
        await c.ExecuteAsync("update task set status = 'in_progress' where id = @id", new { id = inv1.Id });
        await c.ExecuteAsync("update task_line set fact = 7 where task_id = @id", new { id = inv1.Id });
        var v2 = await Xlsx.WriteAsync(_dir, "tasks2.xlsx",
        [
            ["Операция", "Номер", "Код товара", "Штрихкод", "Количество"],
            ["Инвентаризация", "ИНВ-1", "A", null, "11"],
            ["Инвентаризация", "ИНВ-1", null, "14780000005016", "2"],
            ["Инвентаризация", "ИНВ-1", "NEW-1", null, "3"],
            ["Инвентаризация", "ИНВ-2", "B", null, null],
        ]);
        var r2 = await svc.CommitAsync(ImportKind.Tasks, await StoreAsync(svc, v2), Ru);
        Assert.Equal((0, 1, 1), (r2.Counts["tasks_new"], r2.Counts["tasks_updated"], r2.Counts["tasks_unchanged"]));
        Assert.Equal((2, 1), (r2.Counts["lines_updated"], r2.Counts["lines_removed"]));
        Assert.Equal(2, await c.ExecuteScalarAsync<int>("select version from task where id = @id", new { id = inv1.Id }));
        var after = (await c.QueryAsync<(string Code, decimal? Plan, decimal Fact, bool Removed)>("""
            select i.code, l.plan, l.fact, l.removed from task_line l join item i on i.id = l.item_id where l.task_id = @id order by l.line_no
            """, new { id = inv1.Id })).ToList();
        Assert.Equal([("A", 11m, 7m, false), ("A", 2m, 7m, false), ("B", 5.5m, 7m, true), ("NEW-1", 3m, 7m, false)], after);

        // Завершённое задание не меняется.
        await c.ExecuteAsync("update task set status = 'finished' where id = @id", new { id = inv1.Id });
        var v3 = await Xlsx.WriteAsync(_dir, "tasks3.xlsx", [["Операция", "Номер", "Код товара", "Количество"], ["Инвентаризация", "ИНВ-1", "A", "99"]]);
        var r3 = await svc.PreviewAsync(ImportKind.Tasks, await StoreAsync(svc, v3), Ru);
        Assert.Equal("задание ИНВ-1 уже «Завершено» — не изменено", Assert.Single(r3.Errors).Text("ru"));
        Assert.False(r3.CanCommit);
    }

    [Fact]
    public async Task Same_file_committed_concurrently_is_applied_once()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = Service(ds);
        var path = await Xlsx.WriteAsync(_dir, "t.xlsx",
            [["Операция", "Номер", "Код товара", "Наименование", "Количество"], ["Инвентаризация", "ИНВ-9", "X", "Икс", "1"]]);
        var file = await StoreAsync(svc, path);
        var results = await Task.WhenAll(Enumerable.Range(0, 4).Select(_ => Task.Run(() => svc.CommitAsync(ImportKind.Tasks, file, Ru))));
        Assert.Equal(1, results.Count(r => r.Committed));
        Assert.Equal(3, results.Count(r => r.AlreadyLoaded));
        await using var c = await ds.OpenConnectionAsync();
        Assert.Equal(1L, await c.ExecuteScalarAsync<long>("select count(*) from task_line"));
    }

    [Fact]
    public async Task Number_of_sql_commands_does_not_depend_on_file_size()
    {
        var counts = new List<int>();
        foreach (var n in new[] { 10, 10_000 })
        {
            await using var ds = await pg.CreateDatabaseAsync();
            var svc = Service(ds);
            var items = await Xlsx.WriteAsync(_dir, $"items{n}.xlsx",
                new[] { new string?[] { "Код", "Наименование", "Штрихкод", "Упаковка", "Коэффициент" } }
                    .Concat(Enumerable.Range(1, n).Select(i => new string?[] { $"C{i}", $"Товар {i}", Ean(i), i % 2 == 0 ? "короб" : null, i % 2 == 0 ? "6" : null })));
            var tasks = await Xlsx.WriteAsync(_dir, $"tasks{n}.xlsx",
                new[] { new string?[] { "Операция", "Номер", "Код товара", "Количество" } }
                    .Concat(Enumerable.Range(1, n).Select(i => new string?[] { "Инвентаризация", $"ИНВ-{i % 3}", $"C{i}", "1" })));
            var fi = await StoreAsync(svc, items);
            var ft = await StoreAsync(svc, tasks);
            using var counter = new SqlCounter(SqlCounter.DatabaseOf(ds));
            Assert.True((await svc.CommitAsync(ImportKind.Items, fi, Ru)).Committed);
            Assert.True((await svc.CommitAsync(ImportKind.Tasks, ft, Ru)).Committed);
            counts.Add(counter.Count);
        }
        Assert.True(counts[0] > 10, $"counter works: {counts[0]}");
        Assert.Equal(counts[0], counts[1]);
    }

    /// <summary>EAN-13 с верной контрольной цифрой: 478 + номер.</summary>
    internal static string Ean(int i)
    {
        var body = "478" + i.ToString("D9");
        for (var d = 0; d <= 9; d++)
            if (Signa.Exchange.Codes.Gs1.CheckDigitOk(body + d)) return body + d;
        throw new InvalidOperationException();
    }
}
