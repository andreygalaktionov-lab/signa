using System.Diagnostics;
using System.Text;
using Dapper;
using Signa.Tests.Infrastructure;
using Xunit.Abstractions;

namespace Signa.Tests;

/// <summary>
/// Замеры этапа 3 на одном эмулированном ТСД (HTTPS, подпись, служба целиком): пачка 500 сканов, take задания на 300 строк,
/// порция sync; EXPLAIN ANALYZE новых запросов на наполненной базе. Нагрузка 100 ТСД отложена по решению владельца.
/// Идёт отдельно от остальных тестов (коллекция perf).
/// </summary>
[Collection(PerfCollection.Name)]
public sealed class TsdApiPerfTests(ApiFixture f, ITestOutputHelper output) : IClassFixture<ApiFixture>
{
    private static (double P50, double P95, double Max) Stats(List<double> ms)
    {
        var s = ms.OrderBy(x => x).ToList();
        return (s[(int)(s.Count * 0.5)], s[Math.Min(s.Count - 1, (int)Math.Ceiling(s.Count * 0.95) - 1)], s[^1]);
    }

    [Fact]
    public async Task Single_device_budgets_and_explain()
    {
        // Задание на 300 строк: 300 товаров, у каждого ШК штуки и короба; плюс фон — 100 000 сканов в другом задании.
        var tag = Guid.NewGuid().ToString("N")[..6];
        await using (var c = await f.Ds.OpenConnectionAsync())
        {
            await c.ExecuteAsync("""
                insert into item (code, name, search_text) select 'P' || @tag || g, 'Товар ' || g, lower('P' || @tag || g || '|товар' || g)
                from generate_series(1, 300) g;
                """, new { tag });
            var items = (await c.QueryAsync<long>("select id from item where code like 'P' || @tag || '%' order by id", new { tag })).ToList();
            foreach (var (id, i) in items.Select((x, i) => (x, i)))
            {
                var box = await c.ExecuteScalarAsync<long>("insert into package (item_id, name, factor) values (@id, 'короб', 6) returning id", new { id });
                await c.ExecuteAsync("insert into barcode (value, item_id, package_id, source) values (@a, @id, null, 'excel'), (@b, @id, @box, 'excel')",
                    new { a = ApiFixture.NextEan(), b = ApiFixture.NextEan(), id, box });
            }
            var task = await c.ExecuteScalarAsync<long>("insert into task (kind, source, number, multi_executor) values ('inventory', 'excel', 'PERF-' || @tag, true) returning id", new { tag });
            await c.ExecuteAsync("insert into task_line (task_id, line_no, item_id, plan) select @task, row_number() over (order by i), i, 5 from unnest(@items) i",
                new { task, items = items.ToArray() });
            var bg = await c.ExecuteScalarAsync<long>("insert into task (kind, source, number) values ('inventory', 'excel', 'BG-' || @tag) returning id", new { tag });
            var bgLine = await c.ExecuteScalarAsync<long>("insert into task_line (task_id, line_no, item_id, plan) values (@bg, 1, @i, 1) returning id", new { bg, i = items[0] });
            var dev = await c.ExecuteScalarAsync<long>("insert into device (name, public_key) values ('BG', '\\x01') returning id");
            await c.ExecuteAsync("""
                insert into scan_event (uuid, device_id, device_seq, task_id, line_id, raw, kind, qty, item_id)
                select gen_random_uuid(), @dev, g, @bg, @bgLine, 'x', 'scan', 1, @i from generate_series(1, 100000) g
                """, new { dev, bg, bgLine, i = items[0] });
            await c.ExecuteAsync("analyze scan_event; analyze task_line; analyze barcode; analyze item; analyze task");
        }
        var taskUuid = await f.ScalarAsync<Guid>("select uuid from task where number = 'PERF-' || @tag", new { tag });
        List<string> codes;
        await using (var cc = await f.Ds.OpenConnectionAsync())
            codes = (await cc.QueryAsync<string>(
                "select b.value from barcode b join item i on i.id = b.item_id where i.code like 'P' || @tag || '%' order by b.id", new { tag })).ToList();

        using var emu = await f.PairedAsync();
        var sw = new Stopwatch();

        // take задания на 300 строк (с 600 штрихкодами).
        var take = new List<double>();
        for (var i = 0; i < 30; i++)
        {
            sw.Restart();
            var r = await emu.TakeAsync(taskUuid);
            take.Add(sw.Elapsed.TotalMilliseconds);
            Assert.True(r.Ok);
            Assert.Equal(300, r.Json.GetProperty("lines").GetArrayLength());
        }

        // Пачки по 500 сканов (штуки, короба, по всем строкам).
        var batch = new List<double>();
        for (var b = 0; b < 30; b++)
        {
            for (var i = 0; i < 500; i++) emu.Scan(taskUuid, codes[(b * 500 + i) % codes.Count]);
            sw.Restart();
            var r = await emu.FlushAsync();
            batch.Add(sw.Elapsed.TotalMilliseconds);
            Assert.True(r.Single().Ok);
        }
        // Пачки по 20 (обычный темп одного ТСД).
        var small = new List<double>();
        for (var b = 0; b < 100; b++)
        {
            for (var i = 0; i < 20; i++) emu.Scan(taskUuid, codes[(b * 20 + i) % codes.Count]);
            sw.Restart();
            Assert.True((await emu.FlushAsync()).Single().Ok);
            small.Add(sw.Elapsed.TotalMilliseconds);
        }

        // sync: первая полная порция справочника (5000 строк) и пустая дельта base.
        var catalog = new List<double>();
        for (var i = 0; i < 10; i++)
        {
            sw.Restart();
            var r = await emu.GetAsync("/api/v1/sync?since=0&limit=5000&scope=catalog");
            catalog.Add(sw.Elapsed.TotalMilliseconds);
            Assert.True(r.Ok);
        }
        await emu.SyncAsync();
        var delta = new List<double>();
        for (var i = 0; i < 100; i++)
        {
            sw.Restart();
            var r = await emu.GetAsync($"/api/v1/sync?since={emu.BaseCursor}");
            delta.Add(sw.Elapsed.TotalMilliseconds);
            Assert.True(r.Ok);
        }
        var hb = new List<double>();
        for (var i = 0; i < 100; i++)
        {
            sw.Restart();
            Assert.True((await emu.HeartbeatAsync()).Ok);
            hb.Add(sw.Elapsed.TotalMilliseconds);
        }

        var report = new StringBuilder();
        void Line(string name, List<double> ms)
        {
            var (p50, p95, max) = Stats(ms);
            report.AppendLine(FormattableString.Invariant($"{name,-34} n={ms.Count,4}  p50={p50,7:F1} ms  p95={p95,7:F1} ms  max={max,7:F1} ms"));
        }
        Line("take 300 lines / 600 barcodes", take);
        Line("scans batch 500", batch);
        Line("scans batch 20", small);
        Line("sync catalog page 5000", catalog);
        Line("sync base empty delta", delta);
        Line("heartbeat", hb);
        output.WriteLine(report.ToString());
        Console.WriteLine(report.ToString());

        Assert.True(Stats(batch).P95 < 1000, "batch 500 ≤ 1 s");
        Assert.True(Stats(take).P95 < 300, "take 300 lines ≤ 300 ms");

        // EXPLAIN ANALYZE ключевых новых запросов (база: ~100 000 сканов, 300 строк задания).
        await using var cx = await f.Ds.OpenConnectionAsync();
        var taskId = await cx.ExecuteScalarAsync<long>("select id from task where uuid = @taskUuid", new { taskUuid });
        var bgLineId = await cx.ExecuteScalarAsync<long>("select l.id from task_line l join task t on t.id = l.task_id where t.number = 'BG-' || @tag", new { tag });
        var queries = new (string Name, string Sql)[]
        {
            ("fact recompute (300 lines)", $"""
                select x.id, coalesce(b.qty, 0) + coalesce(s.sum, 0)
                from unnest(array(select id from task_line where task_id = {taskId})) x(id)
                left join lateral (select e.id, e.qty from scan_event e
                                   where e.line_id = x.id and e.kind in ('set_qty', 'reset_line') and not e.undone and e.reject is null
                                   order by e.id desc limit 1) b on true
                left join lateral (select sum(e.qty) as sum from scan_event e
                                   where e.line_id = x.id and e.id > coalesce(b.id, 0) and e.kind = 'scan' and not e.undone and e.reject is null) s on true
                """),
            ("fact recompute (hot line, 100 000 scans)", $"""
                select coalesce(s.sum, 0) from (select {bgLineId}::bigint as id) x
                left join lateral (select e.id, e.qty from scan_event e
                                   where e.line_id = x.id and e.kind in ('set_qty', 'reset_line') and not e.undone and e.reject is null
                                   order by e.id desc limit 1) b on true
                left join lateral (select sum(e.qty) as sum from scan_event e
                                   where e.line_id = x.id and e.id > coalesce(b.id, 0) and e.kind = 'scan' and not e.undone and e.reject is null) s on true
                """),
            ("stored events of batch", "select e.uuid from scan_event e where (e.device_id = 1 and e.device_seq = any(array[1,2,3]::bigint[])) or e.uuid = any(array['00000000-0000-0000-0000-000000000001'::uuid])"),
            ("barcodes of batch", $"select b.value from barcode b join item i on i.id = b.item_id and not i.deleted left join package p on p.id = b.package_id where b.value = any(array['{codes[0]}','{codes[1]}']) and not b.deleted"),
            ("marking held in task", $"select e.task_id from unnest(array['{taskUuid}'::uuid], array['x']) u(tu, m) join task t on t.uuid = u.tu join scan_event e on e.task_id = t.id and e.marking_key = u.m and e.kind = 'scan' and not e.undone and e.reject is null"),
            ("candidate lines by (task, barcode)", $"select l.id from unnest(array['{taskUuid}'::uuid], array['{codes[0]}']) u(tu, v) join task t on t.uuid = u.tu join barcode b on b.value = u.v and not b.deleted join task_line l on l.task_id = t.id and l.item_id = b.item_id and l.variant_id is null"),
            ("take: barcodes of task items", $"select b.id from barcode b where not b.deleted and b.item_id in (select l.item_id from task t join task_line l on l.task_id = t.id where t.uuid = '{taskUuid}')"),
            ("tasks list", "select t.uuid, (select count(*) from task_line l where l.task_id = t.id and not l.removed) from task t where t.status in ('new','in_progress','paused') order by t.doc_date desc nulls last, t.id desc limit 500"),
            ("items search", "select id from item where not deleted and search_text like '%товар12%' order by name limit 50"),
        };
        foreach (var (name, sql) in queries)
        {
            var plan = (await cx.QueryAsync<string>("explain (analyze, costs off, timing on, summary on) " + sql)).ToList();
            output.WriteLine($"--- {name}\n{string.Join('\n', plan)}");
            Console.WriteLine($"--- {name}\n{string.Join('\n', plan)}");
        }
    }
}
