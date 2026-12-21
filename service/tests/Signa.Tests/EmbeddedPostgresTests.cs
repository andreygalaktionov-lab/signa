using Microsoft.Extensions.Logging.Abstractions;
using Npgsql;
using Signa.Data.Postgres;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Жизненный цикл встроенного PostgreSQL — тот же, что у установленной службы.</summary>
public sealed class EmbeddedPostgresTests : IDisposable
{
    private readonly string _root = TestPaths.NewTempDir("epg");

    public void Dispose()
    {
        NpgsqlConnection.ClearAllPools();
        TestPaths.TryDelete(_root);
    }

    private EmbeddedPostgres Create(int? port = null) =>
        new(TestPaths.PgOptions(_root, port), NullLogger<EmbeddedPostgres>.Instance);

    [Fact]
    public async Task Initialize_start_restart_after_crash_backup_stop()
    {
        var pg = Create();
        Assert.False(pg.IsInitialized);
        await pg.InitializeAsync();
        Assert.True(pg.IsInitialized);
        Assert.False(Directory.Exists(pg.Options.DataDir + ".init-tmp"));
        var pgVersionTime = File.GetLastWriteTimeUtc(Path.Combine(pg.Options.DataDir, "PG_VERSION"));

        await pg.InitializeAsync(); // повторный вызов кластер не трогает
        Assert.Equal(pgVersionTime, File.GetLastWriteTimeUtc(Path.Combine(pg.Options.DataDir, "PG_VERSION")));

        try
        {
            await pg.StartAsync();
            Assert.Equal(1, await ScalarAsync(pg.ConnectionString(), "select 1"));

            // База службы создана, слушает только localhost.
            Assert.Equal("127.0.0.1", await ScalarAsync<string>(pg.ConnectionString(), "show listen_addresses"));

            // Без пароля не пускает.
            var noPassword = new NpgsqlConnectionStringBuilder(pg.ConnectionString()) { Password = "wrong" }.ConnectionString;
            await Assert.ThrowsAsync<PostgresException>(() => ScalarAsync(noPassword, "select 1"));

            // Служба упала, PostgreSQL остался работать: новый экземпляр службы (на другом порту из настроек) перезапускает его.
            NpgsqlConnection.ClearAllPools();
            var port2 = TestPaths.FreePort();
            var pg2 = Create(port2);
            await pg2.StartAsync();
            Assert.Equal(port2, await ScalarAsync(pg2.ConnectionString(), "select inet_server_port()"));
            pg = pg2;

            var dump = Path.Combine(_root, "backups", "test.dump");
            await pg.DumpAsync(pg.Options.Database, dump);
            Assert.True(new FileInfo(dump).Length > 0);
            Assert.False(File.Exists(dump + ".part"));
        }
        finally
        {
            NpgsqlConnection.ClearAllPools();
            await pg.StopAsync();
        }
        Assert.False(await pg.IsRunningAsync());
        await pg.StopAsync(); // остановка остановленного — не ошибка
    }

    [Fact]
    public async Task Missing_binaries_give_actionable_error()
    {
        var pg = new EmbeddedPostgres(new PostgresOptions
        {
            BinDir = Path.Combine(_root, "nope"),
            DataDir = Path.Combine(_root, "pgdata"),
            PasswordFile = Path.Combine(_root, "pg.pwd"),
        }, NullLogger<EmbeddedPostgres>.Instance);
        var e = await Assert.ThrowsAsync<EmbeddedPostgresException>(() => pg.InitializeAsync());
        Assert.Contains("BinDir", e.Message);
    }

    private static Task<int> ScalarAsync(string cs, string sql) => ScalarAsync<int>(cs, sql);

    private static async Task<T> ScalarAsync<T>(string cs, string sql)
    {
        await using var c = new NpgsqlConnection(cs);
        await c.OpenAsync();
        await using var cmd = new NpgsqlCommand(sql, c);
        return (T)(await cmd.ExecuteScalarAsync())!;
    }
}
