using Dapper;
using Npgsql;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Приём сканов без HTTP: число SQL-запросов не зависит от размера пачки, гонка кода маркировки, время ТСД.</summary>
[Collection(PgCollection.Name)]
public sealed class ScanIngestTests(PostgresFixture pg)
{
    private static async Task<(long Device, Guid Task, long Line, string Ean, string Box, long ItemB, string EanB)> SeedAsync(NpgsqlConnection c)
    {
        var device = await c.ExecuteScalarAsync<long>("insert into device (name, public_key) values ('ТСД-1', '\\x01') returning id");
        var item = await c.ExecuteScalarAsync<long>("insert into item (code, name) values ('A', 'Сок') returning id");
        var itemB = await c.ExecuteScalarAsync<long>("insert into item (code, name, uses_marking) values ('B', 'Сигареты', true) returning id");
        var box = await c.ExecuteScalarAsync<long>("insert into package (item_id, name, factor) values (@item, 'короб', 12) returning id", new { item });
        var ean = ExcelImportTests.Ean(1);
        var eanBox = ExcelImportTests.Ean(2);
        var eanB = ExcelImportTests.Ean(3);
        await c.ExecuteAsync("insert into barcode (value, item_id, package_id, source) values (@ean, @item, null, 'excel'), (@eanBox, @item, @box, 'excel'), (@eanB, @itemB, null, 'excel')",
            new { ean, item, eanBox, box, eanB, itemB });
        var task = await c.ExecuteScalarAsync<long>("insert into task (kind, source, number, multi_executor) values ('inventory', 'excel', 'ИНВ-1', true) returning id");
        var line = await c.ExecuteScalarAsync<long>("insert into task_line (task_id, line_no, item_id, plan) values (@task, 1, @item, 10) returning id", new { task, item });
        await c.ExecuteAsync("insert into task_line (task_id, line_no, item_id, plan) values (@task, 2, @itemB, 1)", new { task, itemB });
        return (device, await c.ExecuteScalarAsync<Guid>("select uuid from task where id = @task", new { task }), line, ean, eanBox, itemB, eanB);
    }

    private static List<ScanEventIn> Events(int n, long fromSeq, Guid task, Func<int, string> raw) =>
        Enumerable.Range(0, n).Select(i => new ScanEventIn(Guid.NewGuid(), fromSeq + i, "scan", task, null, null, raw(i), null, null,
            "2026-12-21T12:00:00+03:00", null, null, null, null)).ToList();

    [Fact]
    public async Task Batch_of_10_and_500_uses_the_same_number_of_sql_commands()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        (long Device, Guid Task, long Line, string Ean, string Box, long ItemB, string EanB) s;
        await using (var c = await ds.OpenConnectionAsync()) s = await SeedAsync(c);
        // Смешанная пачка: штуки, короба, коды маркировки, неизвестные ШК, мусор, товар не из задания отсутствует.
        long seq = 1;
        string Raw(int i) => (i % 5) switch
        {
            0 => s.Ean, 1 => s.Box, 2 => $"010{s.EanB}21S{seq + i:D6}\u001D93AbCd", 3 => ExcelImportTests.Ean(100_000 + i), _ => "https://x.uz/" + i,
        };
        var counts = new List<int>();
        foreach (var n in new[] { 10, 500 })
        {
            using var counter = new SqlCounter(SqlCounter.DatabaseOf(ds));
            var r = await ScanIngest.IngestAsync(ds, s.Device, new ScanBatchIn(Events(n, seq, s.Task, Raw)), default);
            seq += n;
            counts.Add(counter.Count);
            Assert.Equal(n / 5, r.Rejected.Count); // ссылки
            Assert.Equal(n / 5, r.WithoutItem.Count);
        }
        Assert.Equal(counts[0], counts[1]);
        Assert.InRange(counts[0], 5, 12);
        await using var cc = await ds.OpenConnectionAsync();
        Assert.Equal(102m * 13, await cc.ExecuteScalarAsync<decimal>("select fact from task_line where id = @l", new { l = s.Line }));
    }

    [Fact]
    public async Task Same_marking_code_from_parallel_batches_is_accepted_once()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        (long Device, Guid Task, long Line, string Ean, string Box, long ItemB, string EanB) s;
        long d2, d3;
        await using (var c = await ds.OpenConnectionAsync())
        {
            s = await SeedAsync(c);
            d2 = await c.ExecuteScalarAsync<long>("insert into device (name, public_key) values ('ТСД-2', '\\x02') returning id");
            d3 = await c.ExecuteScalarAsync<long>("insert into device (name, public_key) values ('ТСД-3', '\\x03') returning id");
        }
        var codes = Enumerable.Range(0, 100).Select(i => $"010{s.EanB}21R{i:D5}\u001D93AbCd").ToList();
        var results = await Task.WhenAll(new[] { s.Device, d2, d3 }.Select(d =>
            ScanIngest.IngestAsync(ds, d, new ScanBatchIn(Events(100, 1, s.Task, i => codes[i]).Select(e => e with { CodeType = "datamatrix" }).ToList()), default)));
        Assert.Equal(200, results.Sum(r => r.Rejected.Count(x => x.Code == "marking_duplicate")));
        await using var cc = await ds.OpenConnectionAsync();
        Assert.Equal(100m, await cc.ExecuteScalarAsync<decimal>("select fact from task_line where item_id = @i", new { i = s.ItemB }));
        Assert.Equal(300L, await cc.ExecuteScalarAsync<long>("select count(*) from scan_event"));
    }

    [Theory]
    [InlineData("2026-12-21T12:00:00+03:00", "2026-12-21T09:00:00Z", 180)]
    [InlineData("2026-12-21T14:00:00+05:00", "2026-12-21T09:00:00Z", 300)]
    [InlineData("2026-12-21T09:00:00Z", "2026-12-21T09:00:00Z", 0)]
    [InlineData("2026-12-21T09:00:00", "2026-12-21T09:00:00Z", 0)]
    public void Device_time_parsing(string t, string utc, int offset)
    {
        var (time, off) = ScanIngest.ParseTime(t);
        Assert.Equal(DateTime.Parse(utc, null, System.Globalization.DateTimeStyles.AdjustToUniversal), time);
        Assert.Equal(DateTimeKind.Utc, time!.Value.Kind);
        Assert.Equal((short)offset, off);
        Assert.Equal((null, null), ScanIngest.ParseTime("вчера"));
    }
}
