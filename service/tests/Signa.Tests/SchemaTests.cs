using Dapper;
using Npgsql;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Свойства схемы v1, на которых держатся постулаты: идемпотентность по uuid, курсор rev, уникальность ШК и маркировки.</summary>
[Collection(PgCollection.Name)]
public sealed class SchemaTests(PostgresFixture pg)
{
    private const string InsertScan = """
        insert into scan_event (uuid, device_id, device_seq, task_id, raw, kind, marking_code, marking_key)
        values (@uuid, @device, @seq, @task, @raw, @kind, @marking, @marking)
        on conflict do nothing
        """;

    private static async Task<(long Device1, long Device2, long Task)> SeedAsync(NpgsqlConnection c)
    {
        var d1 = await c.ExecuteScalarAsync<long>("insert into device (name, public_key) values ('ТСД-1', '\\x01') returning id");
        var d2 = await c.ExecuteScalarAsync<long>("insert into device (name, public_key) values ('ТСД-2', '\\x02') returning id");
        var t = await c.ExecuteScalarAsync<long>(
            "insert into task (kind, source, number) values ('inventory', 'excel', 'ИНВ-1') returning id");
        return (d1, d2, t);
    }

    [Fact]
    public async Task Scan_resend_is_idempotent_by_uuid_and_device_seq()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using var c = await ds.OpenConnectionAsync();
        var (d1, _, task) = await SeedAsync(c);
        var uuid = Guid.NewGuid();

        var first = await c.ExecuteAsync(InsertScan, new { uuid, device = d1, seq = 1L, task, raw = "4780000005012", kind = "scan", marking = (string?)null });
        var sameUuid = await c.ExecuteAsync(InsertScan, new { uuid, device = d1, seq = 1L, task, raw = "4780000005012", kind = "scan", marking = (string?)null });
        var sameSeq = await c.ExecuteAsync(InsertScan, new { uuid = Guid.NewGuid(), device = d1, seq = 1L, task, raw = "4780000005012", kind = "scan", marking = (string?)null });

        Assert.Equal((1, 0, 0), (first, sameUuid, sameSeq));
        Assert.Equal(1L, await c.ExecuteScalarAsync<long>("select count(*) from scan_event"));
    }

    [Fact]
    public async Task Same_marking_code_counts_once_per_task_even_from_two_devices()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using var c = await ds.OpenConnectionAsync();
        var (d1, d2, task) = await SeedAsync(c);
        const string km = "0104780000005012215Fh3kQ";

        var a = await c.ExecuteAsync(InsertScan, new { uuid = Guid.NewGuid(), device = d1, seq = 1L, task, raw = km, kind = "scan", marking = km });
        var b = await c.ExecuteAsync(InsertScan, new { uuid = Guid.NewGuid(), device = d2, seq = 1L, task, raw = km, kind = "scan", marking = km });
        var undo = await c.ExecuteAsync(InsertScan, new { uuid = Guid.NewGuid(), device = d1, seq = 2L, task, raw = km, kind = "undo", marking = km });

        Assert.Equal((1, 0, 1), (a, b, undo));

        // Отменённый скан не мешает отсканировать ту же пачку снова (миграция 0003).
        await c.ExecuteAsync("update scan_event set undone = true where task_id = @task and marking_code = @km and kind = 'scan'", new { task, km });
        var again = await c.ExecuteAsync(InsertScan, new { uuid = Guid.NewGuid(), device = d2, seq = 2L, task, raw = km, kind = "scan", marking = km });
        var twice = await c.ExecuteAsync(InsertScan, new { uuid = Guid.NewGuid(), device = d1, seq = 3L, task, raw = km, kind = "scan", marking = km });
        Assert.Equal((1, 0), (again, twice));

        // С миграции 0005 уникальность — по ключу пачки (GTIN + серийный номер), а не по строке кода.
        const string key = "04780000005019\u001D5Fh3kQ";
        var k1 = await c.ExecuteAsync(InsertScan.Replace("@marking)", "@key)"), new { uuid = Guid.NewGuid(), device = d1, seq = 10L, task, raw = "x", kind = "scan", marking = "0104780000005019215Fh3kQ\u001D93AAAA", key });
        var k2 = await c.ExecuteAsync(InsertScan.Replace("@marking)", "@key)"), new { uuid = Guid.NewGuid(), device = d2, seq = 10L, task, raw = "y", kind = "scan", marking = "0104780000005019215Fh3kQ\u001D93BBBB", key });
        Assert.Equal((1, 0), (k1, k2));
    }

    [Fact]
    public async Task Unknown_barcode_is_one_row_per_task_or_collection_and_file_hash_is_unique()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using var c = await ds.OpenConnectionAsync();
        var (_, _, task) = await SeedAsync(c);
        const string upsert = """
            insert into unknown_barcode (task_id, value) values (@task, @v)
            on conflict (task_id, value) do update set scan_count = unknown_barcode.scan_count + 1, last_at = now()
            """;
        foreach (var t in new long?[] { null, null, task, task, task })
            await c.ExecuteAsync(upsert, new { task = t, v = "4780000005012" });
        var counts = (await c.QueryAsync<int>("select scan_count from unknown_barcode order by task_id nulls first")).ToList();
        Assert.Equal([2, 3], counts);

        var hash = new byte[32];
        const string batch = "insert into inbox_batch (kind, file_sha256) values ('items', @hash) on conflict do nothing";
        Assert.Equal(1, await c.ExecuteAsync(batch, new { hash }));
        Assert.Equal(0, await c.ExecuteAsync(batch, new { hash }));
    }

    [Fact]
    public async Task Barcode_has_one_owner_unless_it_comes_from_1c()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using var c = await ds.OpenConnectionAsync();
        var i1 = await c.ExecuteScalarAsync<long>("insert into item (code, name) values ('00-1', 'Сок') returning id");
        var i2 = await c.ExecuteScalarAsync<long>("insert into item (code, name) values ('00-2', 'Чай') returning id");
        await c.ExecuteAsync("insert into barcode (value, item_id, source) values ('4780000005012', @i1, 'excel')", new { i1 });

        var e = await Assert.ThrowsAsync<PostgresException>(() =>
            c.ExecuteAsync("insert into barcode (value, item_id, source) values ('4780000005012', @i2, 'tsd')", new { i2 }));
        Assert.Equal(PostgresErrorCodes.UniqueViolation, e.SqlState);
        await c.ExecuteAsync("insert into barcode (value, item_id, source) values ('4780000005029', @i1, '1c'), ('4780000005029', @i2, '1c')", new { i1, i2 });
    }

    [Fact]
    public async Task Rev_grows_on_real_changes_only_and_is_shared_across_tables()
    {
        await using var ds = await pg.CreateDatabaseAsync();
        await using var c = await ds.OpenConnectionAsync();
        var (id, rev1) = await c.QuerySingleAsync<(long, long)>("insert into item (code, name) values ('00-1', 'Сок') returning id, rev");
        var revUser = await c.ExecuteScalarAsync<long>("insert into app_user (name, role) values ('Алишер', 'picker') returning rev");
        var rev2 = await c.ExecuteScalarAsync<long>("update item set name = 'Сок Bahor' where id = @id returning rev", new { id });
        var rev3 = await c.ExecuteScalarAsync<long>("update item set name = 'Сок Bahor' where id = @id returning rev", new { id });
        // Попытка выставить rev вручную не проходит мимо счётчика.
        var rev4 = await c.ExecuteScalarAsync<long>("update item set rev = 1, deleted = true where id = @id returning rev", new { id });

        Assert.True(revUser > rev1);
        Assert.True(rev2 > revUser);
        Assert.Equal(rev2, rev3);
        Assert.True(rev4 > rev2);
    }

    [Fact]
    public async Task Lower_works_for_cyrillic_and_uzbek_latin()
    {
        // initdb с ICU: нормализация search_text одинакова на любой Windows.
        await using var ds = await pg.CreateDatabaseAsync();
        await using var c = await ds.OpenConnectionAsync();
        Assert.Equal("сок ёлка oʻzbek", await c.ExecuteScalarAsync<string>("select lower('СОК ЁЛКА OʻZBEK')"));
    }
}
