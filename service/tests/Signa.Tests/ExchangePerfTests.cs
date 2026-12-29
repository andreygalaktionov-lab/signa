using System.Diagnostics;
using Dapper;
using Signa.Exchange.Export;
using Signa.Exchange.Import;
using Signa.Tests.Infrastructure;
using Xunit.Abstractions;

namespace Signa.Tests;

/// <summary>
/// Замеры этапа 2. Идут отдельно от остальных тестов (после них, без параллельной нагрузки на тот же PostgreSQL),
/// иначе цифры показывают загрузку ВМ, а не загрузку файла.
/// </summary>
[Collection(PerfCollection.Name)]
public sealed class ExchangePerfTests(PostgresFixture pg, ITestOutputHelper output) : IDisposable
{
    private readonly string _dir = TestPaths.NewTempDir("xp");

    public void Dispose() => TestPaths.TryDelete(_dir);

    private static readonly ImportOptions Ru = new() { Lang = "ru" };

    /// <summary>
    /// «Проверить файл» откатывает загрузку, и autovacuum успевает записать статистику пустых таблиц до «Загрузить».
    /// С такой статистикой план проверки штрихкодов уходил в вложенные циклы на десятки минут.
    /// </summary>
    [Fact]
    public async Task Commit_after_preview_does_not_depend_on_stale_statistics()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var svc = new ImportService(ds, Path.Combine(_dir, "inbox"));
        const int rows = 60_000;
        var path = await Xlsx.WriteAsync(_dir, "stale.xlsx",
            new[] { new string?[] { "Код", "Наименование", "Упаковка", "Коэффициент", "Штрихкод" } }
                .Concat(Enumerable.Range(1, rows).Select(i => i % 2 == 1
                    ? new string?[] { $"S{(i + 1) / 2:D6}", $"Товар {i}", null, null, ExcelImportTests.Ean(i) }
                    : new string?[] { $"S{(i + 1) / 2:D6}", null, "короб", "12", ExcelImportTests.Ean(i) })));
        await using var f = File.OpenRead(path);
        var file = await svc.StoreAsync(f, "stale.xlsx");
        await svc.PreviewAsync(ImportKind.Items, file, Ru);
        await using (var c = await ds.OpenConnectionAsync())
            foreach (var table in new[] { "item", "barcode", "package", "item_variant" })
                await c.ExecuteAsync("analyze " + table); // страницы есть, живых строк нет: reltuples = 0

        using var limit = new CancellationTokenSource(TimeSpan.FromSeconds(90));
        var sw = Stopwatch.StartNew();
        var commit = await svc.CommitAsync(ImportKind.Items, file, Ru, limit.Token);
        output.WriteLine($"commit {rows} rows after vacuum analyze of empty tables: {sw.ElapsedMilliseconds} ms");
        Assert.Equal((rows, 0), (commit.Rows, commit.TotalErrors));
        Assert.Equal(rows, commit.Counts["barcodes_new"]);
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
