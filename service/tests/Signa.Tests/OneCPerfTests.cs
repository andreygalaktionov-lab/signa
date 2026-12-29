using System.Diagnostics;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;
using Xunit.Abstractions;

namespace Signa.Tests;

/// <summary>Первая выгрузка из 1С: 100 000 товаров и 300 000 штрихкодов порциями по 1000 (docs/spec/plan.md, этап 2: не дольше 10 минут).</summary>
[Collection(ServiceCollection.Name)]
public sealed class OneCPerfTests(ApiFixture f, ITestOutputHelper output) : IClassFixture<ApiFixture>
{
    [Fact]
    public async Task First_catalog_100k_items_300k_barcodes()
    {
        const int items = 100_000, batch = 1000;
        OneCCatalog Batch(int from) => new(null, null, Enumerable.Range(from, batch).Select(i => new OneCItem(
            $"perf-{i:D8}", i.ToString("D8"), "AR-" + i, "Товар номер " + i, "шт", false, false, false, [new OneCPackage("box", "короб", 12)],
            [new(ExcelImportTests.Ean(200_000_000 + i * 3), null), new(ExcelImportTests.Ean(200_000_001 + i * 3), null), new(ExcelImportTests.Ean(200_000_002 + i * 3), "box")])).ToList());

        var total = Stopwatch.StartNew();
        double worst = 0;
        for (var i = 0; i < items; i += batch)
        {
            var sw = Stopwatch.StartNew();
            var r = await OneCApi.CatalogAsync(f.Ds, Batch(i), default);
            Assert.Empty(r.Errors);
            worst = Math.Max(worst, sw.Elapsed.TotalMilliseconds);
        }
        total.Stop();
        Assert.Equal(items * 3, await f.ScalarAsync<long>("select count(*) from barcode where source = '1c' and not deleted"));

        var again = Stopwatch.StartNew();
        await OneCApi.CatalogAsync(f.Ds, Batch(50_000), default);
        output.WriteLine($"100k items + 300k barcodes: {total.Elapsed.TotalSeconds:0.0} s, worst batch {worst:0} ms, same batch again {again.Elapsed.TotalMilliseconds:0} ms");
        Assert.True(total.Elapsed < TimeSpan.FromMinutes(5), $"first load took {total.Elapsed}");
        Assert.True(worst < 10_000, $"worst batch {worst:0} ms"); // 1С ждёт ответ на порцию
    }
}
