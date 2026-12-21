using Dapper;
using Microsoft.Extensions.Logging.Abstractions;
using Npgsql;
using Signa.Data.Migrations;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

[Collection(PgCollection.Name)]
public sealed class MigrationTests(PostgresFixture pg)
{
    private static MigrationRunner Runner(NpgsqlDataSource ds, IMigrationSource? src = null) =>
        new(ds, src ?? new EmbeddedMigrationSource(), NullLogger<MigrationRunner>.Instance);

    private static readonly Migration M1 = new(1, "one", "create table m_one (id bigint primary key);");
    private static readonly Migration M2 = new(2, "two", "create table m_two (id bigint primary key);");

    [Fact]
    public async Task Fresh_database_gets_schema_v1()
    {
        await using var ds = await pg.CreateDatabaseAsync(migrated: false);
        var status = await Runner(ds).MigrateAsync();

        Assert.True(status.CurrentVersion >= 3);
        Assert.Equal(status.TargetVersion, status.CurrentVersion);
        Assert.Empty(status.Pending);

        await using var c = await ds.OpenConnectionAsync();
        var tables = (await c.QueryAsync<string>(
            "select table_name from information_schema.tables where table_schema = 'public'")).ToHashSet();
        string[] expected =
        [
            "warehouse", "item", "item_variant", "package", "barcode", "series",
            "app_user", "device", "pairing_code", "license",
            "task", "task_source", "task_line", "task_executor", "scan_event",
            "outbox", "inbox_batch", "setting", "scanner_preset", "apk_release", "audit_log", "schema_migration",
        ];
        foreach (var t in expected) Assert.Contains(t, tables);
    }

    [Fact]
    public async Task Second_run_is_a_noop()
    {
        await using var ds = await pg.CreateDatabaseAsync(migrated: false);
        await Runner(ds).MigrateAsync();
        var hookCalled = false;
        var status = await Runner(ds).MigrateAsync((_, _, _) => { hookCalled = true; return Task.CompletedTask; });

        Assert.False(hookCalled);
        Assert.Empty(status.Pending);
        await using var c = await ds.OpenConnectionAsync();
        Assert.Equal((long)new EmbeddedMigrationSource().Load().Count, await c.ExecuteScalarAsync<long>("select count(*) from schema_migration"));
    }

    [Fact]
    public async Task Failed_migration_is_rolled_back_entirely()
    {
        await using var ds = await pg.CreateDatabaseAsync(migrated: false);
        var broken = new Migration(2, "broken", "create table m_half (id int); insert into m_half values (1); select 1/0;");
        await Runner(ds, new ListMigrationSource(M1)).MigrateAsync();

        var e = await Assert.ThrowsAsync<MigrationException>(() => Runner(ds, new ListMigrationSource(M1, broken)).MigrateAsync());
        Assert.Contains("0002_broken", e.Message);

        await using (var c = await ds.OpenConnectionAsync())
        {
            Assert.Equal(1, await c.ExecuteScalarAsync<int>("select max(version) from schema_migration"));
            Assert.False(await c.ExecuteScalarAsync<bool>("select to_regclass('m_half') is not null"));
        }

        // Исправленная миграция накатывается со следующего запуска.
        var status = await Runner(ds, new ListMigrationSource(M1, M2)).MigrateAsync();
        Assert.Equal(2, status.CurrentVersion);
    }

    [Fact]
    public async Task Edited_applied_migration_is_rejected()
    {
        await using var ds = await pg.CreateDatabaseAsync(migrated: false);
        await Runner(ds, new ListMigrationSource(M1)).MigrateAsync();
        var edited = M1 with { Sql = M1.Sql + " -- edited" };
        var e = await Assert.ThrowsAsync<MigrationException>(() => Runner(ds, new ListMigrationSource(edited)).MigrateAsync());
        Assert.Contains("changed after it had been applied", e.Message);
    }

    [Fact]
    public void Line_endings_do_not_change_checksum()
    {
        Assert.Equal(new Migration(1, "a", "select 1;\nselect 2;").Checksum, new Migration(1, "a", "select 1;\r\nselect 2;").Checksum);
    }

    [Fact]
    public async Task Database_newer_than_service_is_rejected()
    {
        await using var ds = await pg.CreateDatabaseAsync(migrated: false);
        await Runner(ds, new ListMigrationSource(M1, M2)).MigrateAsync();
        var e = await Assert.ThrowsAsync<MigrationException>(() => Runner(ds, new ListMigrationSource(M1)).MigrateAsync());
        Assert.Contains("newer than the service", e.Message);
    }

    [Fact]
    public async Task Backup_hook_runs_only_for_existing_database_and_before_migration()
    {
        await using var ds = await pg.CreateDatabaseAsync(migrated: false);
        var calls = new List<(int From, int To, bool M2Existed)>();
        Func<int, int, CancellationToken, Task> hook = async (from, to, _) =>
        {
            await using var c = await ds.OpenConnectionAsync();
            calls.Add((from, to, await c.ExecuteScalarAsync<bool>("select to_regclass('m_two') is not null")));
        };

        await Runner(ds, new ListMigrationSource(M1)).MigrateAsync(hook);
        await Runner(ds, new ListMigrationSource(M1, M2)).MigrateAsync(hook);

        Assert.Equal([(0, 1, false), (1, 2, false)], calls);
    }

    [Fact]
    public async Task Concurrent_runners_apply_each_migration_once()
    {
        await using var ds = await pg.CreateDatabaseAsync(migrated: false);
        var results = await Task.WhenAll(Enumerable.Range(0, 4).Select(_ => Task.Run(() => Runner(ds).MigrateAsync())));

        Assert.All(results, r => Assert.Empty(r.Pending));
        await using var c = await ds.OpenConnectionAsync();
        Assert.Equal((long)new EmbeddedMigrationSource().Load().Count, await c.ExecuteScalarAsync<long>("select count(*) from schema_migration"));
    }

    [Fact]
    public void Embedded_migrations_are_numbered_and_named()
    {
        var all = new EmbeddedMigrationSource().Load();
        Assert.NotEmpty(all);
        Assert.Equal(1, all[0].Version);
        Assert.Equal(Enumerable.Range(1, all.Count), all.Select(m => m.Version));
    }
}
