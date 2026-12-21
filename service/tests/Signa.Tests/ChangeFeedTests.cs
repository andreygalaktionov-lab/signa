using System.Collections.Concurrent;
using Dapper;
using Npgsql;
using Signa.Data.Sync;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>ADR-0006: курсор синхронизации не пропускает изменения при параллельных транзакциях.</summary>
[Collection(PgCollection.Name)]
public sealed class ChangeFeedTests(PostgresFixture pg)
{
    private static async Task<List<ChangeRef>> DrainAsync(NpgsqlDataSource ds, SyncCursor since, int limit, Action<SyncCursor>? onCursor = null)
    {
        var all = new List<ChangeRef>();
        await using var c = await ds.OpenConnectionAsync();
        var cursor = since;
        while (true)
        {
            var page = await ChangeFeed.ReadAsync(c, cursor, limit);
            all.AddRange(page.Changes);
            Assert.True(page.Next.CompareTo(cursor) >= 0, "cursor never goes back");
            cursor = page.Next;
            onCursor?.Invoke(cursor);
            if (!page.HasMore) return all;
        }
    }

    [Fact]
    public async Task Change_of_older_open_transaction_is_not_skipped()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using var reader = await ds.OpenConnectionAsync();
        var start = (await ChangeFeed.ReadAsync(reader, SyncCursor.Start, 100)).Next;

        // A берёт rev первой и держит транзакцию; B берёт rev позже и коммитится раньше.
        await using var a = await ds.OpenConnectionAsync();
        await using var txA = await a.BeginTransactionAsync();
        var (idA, revA) = await a.QuerySingleAsync<(long, long)>("insert into item (code, name) values ('A', 'A') returning id, rev", transaction: txA);
        await using (var b = await ds.OpenConnectionAsync())
        {
            var revB = await b.ExecuteScalarAsync<long>("insert into item (code, name) values ('B', 'B') returning rev");
            Assert.True(revB > revA);

            // Наивный курсор «rev > since» уже отдал бы B и ушёл за revA — изменение A потерялось бы навсегда.
            var naive = (await reader.QueryAsync<long>("select rev from item where rev > 0 order by rev")).ToList();
            Assert.Equal([revB], naive);
        }

        var whileOpen = await ChangeFeed.ReadAsync(reader, start, 100);
        Assert.Empty(whileOpen.Changes); // B старше границы ещё нельзя отдавать: A может закоммититься с меньшим rev
        Assert.False(whileOpen.HasMore);

        await txA.CommitAsync();
        var after = await ChangeFeed.ReadAsync(reader, whileOpen.Next, 100);
        Assert.Equal(2, after.Changes.Count);
        Assert.Contains(after.Changes, ch => ch.Id == idA && ch.Rev == revA);
    }

    [Fact]
    public async Task Rolled_back_transaction_does_not_hold_the_feed()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using var a = await ds.OpenConnectionAsync();
        await using (var tx = await a.BeginTransactionAsync())
        {
            await a.ExecuteAsync("insert into item (code, name) values ('X', 'X')", transaction: tx);
            await using (var b = await ds.OpenConnectionAsync())
                await b.ExecuteAsync("insert into app_user (name, role) values ('U', 'picker')");
            await tx.RollbackAsync();
        }

        var seen = await DrainAsync(ds, SyncCursor.Start, 100);
        Assert.Equal("app_user", Assert.Single(seen).Table);
    }

    [Fact]
    public async Task Large_transaction_is_paged_without_loss_or_duplicates()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using (var c = await ds.OpenConnectionAsync())
        {
            await c.ExecuteAsync("insert into item (code, name) select 'c' || g, 'n' || g from generate_series(1, 100) g");
            await c.ExecuteAsync("insert into barcode (value, item_id, source) select 'b' || id, id, 'excel' from item");
        }
        var pages = 0;
        var seen = await DrainAsync(ds, SyncCursor.Start, 30, _ => pages++);
        Assert.Equal(200, seen.Count);
        Assert.Equal(200, seen.Select(s => (s.Table, s.Id)).Distinct().Count());
        Assert.Equal(7, pages); // 6 полных порций по 30 + последняя
        Assert.Equal(seen.OrderBy(s => s.Rev).Select(s => s.Rev), seen.Select(s => s.Rev)); // одна транзакция — порядок rev
    }

    [Fact]
    public async Task Cursor_round_trips_as_string()
    {
        var c = new SyncCursor(123456789012, 42);
        Assert.True(SyncCursor.TryParse(c.ToString(), out var back));
        Assert.Equal(c, back);
        Assert.True(SyncCursor.TryParse("0", out var zero));
        Assert.Equal(SyncCursor.Start, zero);
        Assert.False(SyncCursor.TryParse("abc", out _));
        Assert.False(SyncCursor.TryParse("-5", out _));
        await Task.CompletedTask;
    }

    /// <summary>
    /// Нагрузка: 8 писателей вставляют и меняют строки в двух таблицах, держат транзакции случайное время, часть откатывают;
    /// читатель всё это время тянет изменения маленькими порциями. В конце у читателя — последнее состояние каждой
    /// закоммиченной строки, ничего не пропущено.
    /// </summary>
    [Fact]
    public async Task No_change_is_skipped_under_concurrent_writers()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        var committed = new ConcurrentDictionary<(string, long), long>(); // строка → последний закоммиченный rev
        var seen = new ConcurrentDictionary<(string, long), long>();
        using var stop = new CancellationTokenSource();

        var cursor = SyncCursor.Start;
        var readerTask = Task.Run(async () =>
        {
            await using var c = await ds.OpenConnectionAsync();
            while (!stop.IsCancellationRequested)
            {
                var page = await ChangeFeed.ReadAsync(c, cursor, 7);
                foreach (var ch in page.Changes) seen.AddOrUpdate((ch.Table, ch.Id), ch.Rev, (_, old) => Math.Max(old, ch.Rev));
                cursor = page.Next;
                if (!page.HasMore) await Task.Delay(1);
            }
        });

        var writers = Enumerable.Range(0, 8).Select(w => Task.Run(async () =>
        {
            var rnd = new Random(w);
            var mine = new List<long>();
            await using var c = await ds.OpenConnectionAsync();
            for (var i = 0; i < 40; i++)
            {
                await using var tx = await c.BeginTransactionAsync();
                var local = new List<(string, long, long)>();
                var (id, rev) = await c.QuerySingleAsync<(long, long)>(
                    "insert into item (code, name) values (@code, 'n') returning id, rev", new { code = $"w{w}-{i}" }, tx);
                local.Add(("item", id, rev));
                await Task.Delay(rnd.Next(0, 6));
                if (mine.Count > 0)
                {
                    var target = mine[rnd.Next(mine.Count)];
                    var r2 = await c.ExecuteScalarAsync<long>(
                        "update item set name = @n where id = @target returning rev", new { n = $"v{i}", target }, tx);
                    local.Add(("item", target, r2));
                    var (bid, brev) = await c.QuerySingleAsync<(long, long)>(
                        "insert into barcode (value, item_id, source) values (@v, @target, 'excel') returning id, rev",
                        new { v = $"b{w}-{i}", target }, tx);
                    local.Add(("barcode", bid, brev));
                }
                await Task.Delay(rnd.Next(0, 6));
                if (rnd.Next(5) == 0)
                {
                    await tx.RollbackAsync();
                    continue;
                }
                await tx.CommitAsync();
                mine.Add(id);
                foreach (var (t, rid, r) in local) committed.AddOrUpdate((t, rid), r, (_, old) => Math.Max(old, r));
            }
        })).ToArray();

        await Task.WhenAll(writers);
        await Task.Delay(50);
        await stop.CancelAsync();
        await readerTask;
        // Хвост после остановки писателей — тем же курсором.
        foreach (var ch in await DrainAsync(ds, cursor, 7))
            seen.AddOrUpdate((ch.Table, ch.Id), ch.Rev, (_, old) => Math.Max(old, ch.Rev));

        Assert.True(committed.Count > 200);
        var missed = committed.Where(kv => !seen.TryGetValue(kv.Key, out var r) || r != kv.Value).ToList();
        Assert.Empty(missed);
        Assert.Equal(committed.Count, seen.Count); // откатанное не отдаётся
    }
}
