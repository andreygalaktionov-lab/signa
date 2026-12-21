using System.Diagnostics;
using Dapper;
using Npgsql;
using Signa.Exchange.Export;
using Signa.Exchange.Import;
using Signa.Tests.Infrastructure;
using Xunit.Abstractions;

namespace Signa.Tests;

/// <summary>Выгрузки (contracts/excel-v1.md §3–5) и замер загрузки 100 000 штрихкодов.</summary>
[Collection(PgCollection.Name)]
public sealed class ExcelExportTests(PostgresFixture pg, ITestOutputHelper output) : IDisposable
{
    private readonly string _dir = TestPaths.NewTempDir("xe");

    public void Dispose() => TestPaths.TryDelete(_dir);

    private static readonly ImportOptions Ru = new() { Lang = "ru" };

    private static void Same(string?[] expected, string?[] actual) =>
        Assert.Equal(string.Join(" | ", expected.Select(x => x ?? "∅")), string.Join(" | ", actual.Select(x => x ?? "∅")));

    private async Task<(NpgsqlDataSource Ds, ImportService Svc)> SeedAsync()
    {
        var ds = await pg.CreateDatabaseAsync();
        var svc = new ImportService(ds, Path.Combine(_dir, "inbox"));
        var items = await Xlsx.WriteAsync(_dir, "items.xlsx",
        [
            ["Код", "Артикул", "Наименование", "Штрихкод", "Маркируется"],
            ["A", "A-1", "Сигареты", "4780000000014", "да"],
            ["B", null, "Чай", "4601234567893", null],
        ]);
        var tasks = await Xlsx.WriteAsync(_dir, "tasks.xlsx",
        [
            ["Операция", "Номер", "Дата", "Контрагент", "Код товара", "Количество"],
            ["Инвентаризация", "ИНВ/7", "21.12.2026", "ООО Бахор", "A", "3"],
            ["Инвентаризация", "ИНВ/7", null, null, "B", "2"],
        ]);
        foreach (var (kind, path) in new[] { (ImportKind.Items, items), (ImportKind.Tasks, tasks) })
        {
            await using var f = File.OpenRead(path);
            Assert.True((await svc.CommitAsync(kind, await svc.StoreAsync(f, Path.GetFileName(path)), Ru)).Committed);
        }
        return (ds, svc);
    }

    [Fact]
    public async Task Task_result_has_all_sheets_and_does_not_change_the_task()
    {
        var (ds, _) = await SeedAsync();
        await using var _ds = ds;
        await using var c = await ds.OpenConnectionAsync();
        var task = await c.QuerySingleAsync<(long Id, long Rev)>("select id, rev from task");
        var device = await c.ExecuteScalarAsync<long>("insert into device (name, public_key) values ('ТСД-1', '\\x01') returning id");
        var user = await c.ExecuteScalarAsync<long>("insert into app_user (name, role) values ('Алишер', 'picker') returning id");
        await c.ExecuteAsync("insert into task_executor (task_id, user_id, device_id) values (@t, @user, @device)", new { t = task.Id, user, device });
        const string km1 = "010478000000001421lNLHLmvLVwnev\u001D919jBD\u001D92tytoWeKtgatfShSIgYwLIpDKsCxn7c9v9QRocZ8TwbHE";
        const string km2 = "010478000000001421Sa9CmUdLXEv77\u001D91lEHn\u001D92wTLmEULZvENE3J5ejbyMqnNU1+xPPtDZGnMY0DO2jSuM";
        var seq = 0L;
        foreach (var (km, kind, undone) in new[] { (km1, "scan", false), (km2, "scan", true), (km2, "undo", false) })
        {
            await c.ExecuteAsync("""
                insert into scan_event (uuid, device_id, device_seq, task_id, user_id, raw, kind, marking_code, undone, qty)
                values (gen_random_uuid(), @device, @seq, @t, @user, @km, @kind, @km, @undone, 1)
                """, new { device, seq = ++seq, t = task.Id, user, km, kind, undone });
        }
        await c.ExecuteAsync("update task_line set fact = case when line_no = 1 then 1 else 2 end where task_id = @t", new { t = task.Id });
        var extra = await c.ExecuteScalarAsync<long>("select id from item where code = 'B'");
        await c.ExecuteAsync("insert into task_line (task_id, line_no, item_id, fact) values (@t, 3, @extra, 4)", new { t = task.Id, extra });
        await c.ExecuteAsync("insert into unknown_barcode (task_id, value, scan_count, first_device_id) values (@t, '4780000005019', 2, @device)", new { t = task.Id, device });

        var head = (await TaskResultExport.HeadAsync(c, task.Id, default))!;
        Assert.Equal("Результат_ИНВ_7_2026-12-21.xlsx", TaskResultExport.FileName(head, "ru"));
        using var ms = new MemoryStream();
        await TaskResultExport.WriteAsync(ds, head, "ru", ms);
        var book = Xlsx.Read(ms.ToArray());

        Assert.Equal(["Итог", "Сканы", "Коды маркировки", "Задание", "Без товара"], book.Keys);
        var summary = book["Итог"];
        Same(["A", "A-1", "Сигареты", null, null, "3", "1", "-2", "недобор"], summary[1]);
        Assert.Equal("выполнена", summary[2][8]);
        Same(["B", null, "Чай", null, null, null, "4", null, "не из задания"], summary[3]);
        Assert.Equal(4, book["Сканы"].Count);
        Assert.Contains(book["Сканы"], r => r[5] == "скан (отменён)");
        var marking = Assert.Single(book["Коды маркировки"].Skip(1));
        Assert.Equal(("04780000000014", "lNLHLmvLVwnev"), (marking[0], marking[1]));
        Assert.Contains("⟨GS⟩91", marking[2]);
        Assert.Contains(book["Задание"], r => r[0] == "Исполнители" && r[1] == "Алишер");
        Assert.Contains(book["Задание"], r => r[0] == "Контрагент" && r[1] == "ООО Бахор");
        Same(["4780000005019", null, "2"], book["Без товара"][1][..3]);

        Assert.Equal(task.Rev, await c.ExecuteScalarAsync<long>("select rev from task where id = @t", new { t = task.Id }));
        Assert.Equal(1L, await c.ExecuteScalarAsync<long>("select count(*) from export_log where task_id = @t", new { t = task.Id }));

        foreach (var lang in new[] { "uz", "en" })
        {
            using var other = new MemoryStream();
            await TaskResultExport.WriteAsync(ds, head, lang, other);
            Assert.Equal(lang == "uz" ? "Natija" : "Summary", Xlsx.Read(other.ToArray()).Keys.First());
        }
    }

    [Fact]
    public async Task Barcodes_export_can_be_loaded_back_as_catalog()
    {
        var (ds, svc) = await SeedAsync();
        await using var _ds = ds;
        await using (var c = await ds.OpenConnectionAsync())
        {
            var user = await c.ExecuteScalarAsync<long>("insert into app_user (name, role) values ('Алишер', 'senior') returning id");
            await c.ExecuteAsync("""
                insert into barcode (value, item_id, source, bound_user_id)
                select '4780000005019', id, 'tsd', @user from item where code = 'B'
                """, new { user });
            await c.ExecuteAsync("insert into unknown_barcode (value, scan_count) values ('ART-0042', 3)");
        }
        using var ms = new MemoryStream();
        await BarcodesExport.WriteAsync(ds, "ru", ms);
        var book = Xlsx.Read(ms.ToArray());
        Assert.Equal(["Штрихкоды", "Без товара"], book.Keys);
        var row = book["Штрихкоды"][2]; // строка 2 — скрытая строка-ключ
        Assert.Equal(("B", "Чай", "4780000005019", "Алишер"), (row[0], row[2], row[6], row[8]));
        Assert.Equal(("ART-0042", "3"), (book["Без товара"][1][0], book["Без товара"][1][2]));

        var path = Path.Combine(_dir, "Штрихкоды.xlsx");
        await File.WriteAllBytesAsync(path, ms.ToArray());
        await using var f = File.OpenRead(path);
        var back = await svc.PreviewAsync(ImportKind.Items, await svc.StoreAsync(f, "Штрихкоды.xlsx"), Ru);
        Assert.Null(back.FileError);
        Assert.Equal(1, back.Rows);
        Assert.Empty(back.Errors);
        Assert.Equal(1, back.Counts["items_unchanged"]);
    }

    [Fact]
    public async Task Marked_file_has_error_column()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = new ImportService(ds, Path.Combine(_dir, "inbox"));
        var path = await Xlsx.WriteAsync(_dir, "m.xlsx", [["Код", "Наименование", "Штрихкод"], ["A", "А", "4780000005019"], ["B", "Б", "123"]]);
        await using var f = File.OpenRead(path);
        var file = await svc.StoreAsync(f, "m.xlsx");
        var report = await svc.PreviewAsync(ImportKind.Items, file, Ru);
        using var ms = new MemoryStream();
        await MarkedFile.WriteAsync(file, ImportKind.Items, report, "ru", ms);
        var rows = Xlsx.Read(ms.ToArray())["Товары"];
        Same(["Ошибка", "Строка", "Код", "Наименование", "Штрихкод"], rows[0]);
        Assert.Null(rows[1][0]);
        Same(["штрихкод «123»: неверная длина кода", "3", "B", "Б", "123"], rows[2]);
    }

    /// <summary>Замер: 50 000 товаров × 2 штрихкода = 100 000 строк Товары.xlsx и инвентаризация на 20 000 строк.</summary>
    [Fact]
    public async Task Large_files_100k_barcodes()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = new ImportService(ds, Path.Combine(_dir, "inbox"));
        var sw = Stopwatch.StartNew();
        var path = await Xlsx.WriteAsync(_dir, "big.xlsx",
            new[] { new string?[] { "Код", "Артикул", "Наименование", "Упаковка", "Коэффициент", "Штрихкод" } }
                .Concat(Enumerable.Range(1, 100_000).Select(i =>
                {
                    var item = (i + 1) / 2;
                    return i % 2 == 1
                        ? new string?[] { $"C{item:D6}", $"ART-{item}", $"Товар номер {item} 1 л", null, null, ExcelImportTests.Ean(i) }
                        : new string?[] { $"C{item:D6}", null, null, "короб", "12", ExcelImportTests.Ean(i) };
                })));
        var writeMs = sw.ElapsedMilliseconds;
        var size = new FileInfo(path).Length;

        sw.Restart();
        await using var f = File.OpenRead(path);
        var file = await svc.StoreAsync(f, "big.xlsx");
        var storeMs = sw.ElapsedMilliseconds;

        var before = GC.GetTotalAllocatedBytes(true);
        sw.Restart();
        var preview = await svc.PreviewAsync(ImportKind.Items, file, Ru);
        var previewMs = sw.ElapsedMilliseconds;
        sw.Restart();
        var commit = await svc.CommitAsync(ImportKind.Items, file, Ru);
        var commitMs = sw.ElapsedMilliseconds;
        var allocated = (GC.GetTotalAllocatedBytes(true) - before) / 2;
        Assert.True(commit.Committed);
        Assert.Equal((100_000, 0), (commit.Rows, commit.TotalErrors));
        Assert.Equal((50_000, 100_000), (commit.Counts["items_new"], commit.Counts["barcodes_new"]));

        sw.Restart();
        var again = await svc.CommitAsync(ImportKind.Items, file, Ru);
        var againMs = sw.ElapsedMilliseconds;
        Assert.True(again.AlreadyLoaded);

        var tasks = await Xlsx.WriteAsync(_dir, "inv.xlsx",
            new[] { new string?[] { "Операция", "Номер", "Штрихкод", "Количество" } }
                .Concat(Enumerable.Range(1, 20_000).Select(i => new string?[] { "Инвентаризация", "ИНВ-BIG", ExcelImportTests.Ean(i * 2 - 1), "5" })));
        await using var tf = File.OpenRead(tasks);
        var tfile = await svc.StoreAsync(tf, "inv.xlsx");
        sw.Restart();
        var t = await svc.CommitAsync(ImportKind.Tasks, tfile, Ru);
        var tasksMs = sw.ElapsedMilliseconds;
        Assert.Equal(20_000, t.Counts["lines_total"]);

        await using var c = await ds.OpenConnectionAsync();
        var taskId = await c.ExecuteScalarAsync<long>("select id from task where number = 'ИНВ-BIG'");
        var head = (await TaskResultExport.HeadAsync(c, taskId, default))!;
        sw.Restart();
        using var ms = new MemoryStream();
        await TaskResultExport.WriteAsync(ds, head, "ru", ms);
        var exportMs = sw.ElapsedMilliseconds;

        output.WriteLine($"file 100k rows: {size / 1024} KB, written by test in {writeMs} ms, stored+hashed {storeMs} ms");
        output.WriteLine($"items preview {previewMs} ms (read+COPY {preview.ReadMs:F0} ms, apply {preview.ApplyMs:F0} ms)");
        output.WriteLine($"items commit {commitMs} ms (read+COPY {commit.ReadMs:F0} ms, apply {commit.ApplyMs:F0} ms), managed alloc per run {allocated / 1048576} MB");
        output.WriteLine($"same file again {againMs} ms; tasks 20k lines commit {tasksMs} ms (read {t.ReadMs:F0}, apply {t.ApplyMs:F0}); result export 20k lines {exportMs} ms, {ms.Length / 1024} KB");
        File.WriteAllText(Path.Combine(Path.GetTempPath(), "signa-stage2-perf.txt"),
            $"{size}|{storeMs}|{previewMs}|{preview.ReadMs:F0}|{preview.ApplyMs:F0}|{commitMs}|{commit.ReadMs:F0}|{commit.ApplyMs:F0}|{allocated}|{againMs}|{tasksMs}|{t.ReadMs:F0}|{t.ApplyMs:F0}|{exportMs}|{ms.Length}");

        Assert.True(commitMs < 30_000, $"commit {commitMs} ms");
    }
}
