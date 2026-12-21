using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging.Abstractions;
using Npgsql;
using Signa.Data.Migrations;
using Signa.Data.Postgres;

namespace Signa.Tests.Infrastructure;

/// <summary>Где тесты берут бинарники PostgreSQL. Тот же набор файлов кладёт установщик (ADR-0002).</summary>
public static class PgBinaries
{
    public static string Locate()
    {
        var env = Environment.GetEnvironmentVariable("SIGNA_PG_BIN");
        if (!string.IsNullOrEmpty(env)) return Check(env);
        var tools = @"C:\Projects\_tools\pgsql\bin";
        if (File.Exists(Path.Combine(tools, "pg_ctl.exe"))) return tools;
        var pf = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "PostgreSQL");
        if (Directory.Exists(pf))
        {
            var found = Directory.GetDirectories(pf)
                .Select(d => Path.Combine(d, "bin"))
                .Where(b => File.Exists(Path.Combine(b, "pg_ctl.exe")))
                .OrderByDescending(b => int.TryParse(Path.GetFileName(Path.GetDirectoryName(b)), out var v) ? v : 0)
                .FirstOrDefault();
            if (found != null) return found;
        }
        throw new InvalidOperationException(
            "PostgreSQL binaries not found. Set SIGNA_PG_BIN or unpack the Windows binaries zip into C:\\Projects\\_tools\\pgsql (see service/README.md).");
    }

    private static string Check(string dir) => File.Exists(Path.Combine(dir, "pg_ctl.exe"))
        ? dir
        : throw new InvalidOperationException($"SIGNA_PG_BIN='{dir}' has no pg_ctl.exe");
}

public static class TestPaths
{
    public static string NewTempDir(string prefix)
    {
        var d = Path.Combine(Path.GetTempPath(), "signa-tests", $"{prefix}-{Guid.NewGuid():N}"[..20]);
        Directory.CreateDirectory(d);
        return d;
    }

    public static int FreePort()
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        var port = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return port;
    }

    public static void TryDelete(string dir)
    {
        for (var i = 0; i < 5; i++)
        {
            try
            {
                if (Directory.Exists(dir)) Directory.Delete(dir, recursive: true);
                return;
            }
            catch (IOException) { Thread.Sleep(300); }
            catch (UnauthorizedAccessException) { Thread.Sleep(300); }
        }
    }

    public static PostgresOptions PgOptions(string root, int? port = null) => new()
    {
        BinDir = PgBinaries.Locate(),
        DataDir = Path.Combine(root, "pgdata"),
        PasswordFile = Path.Combine(root, "secrets", "pg.pwd"),
        Port = port ?? FreePort(),
    };
}

/// <summary>
/// Один экземпляр PostgreSQL на прогон (initdb во временную папку). База на тест — копия шаблона:
/// мигрированного (signa_template) или пустого (template0).
/// </summary>
public sealed class PostgresFixture : IAsyncLifetime
{
    private readonly string _root = TestPaths.NewTempDir("pg");
    private int _dbCounter;

    public EmbeddedPostgres Postgres { get; private set; } = null!;

    public async Task InitializeAsync()
    {
        Postgres = new EmbeddedPostgres(TestPaths.PgOptions(_root), NullLogger<EmbeddedPostgres>.Instance);
        await Postgres.InitializeAsync();
        await Postgres.StartAsync();
        await ExecAsync("postgres", "create database signa_template");
        await using var ds = NpgsqlDataSource.Create(Postgres.ConnectionString("signa_template"));
        await new MigrationRunner(ds, new EmbeddedMigrationSource(), NullLogger<MigrationRunner>.Instance).MigrateAsync();
        NpgsqlConnection.ClearAllPools();
    }

    /// <summary>Новая база для теста. migrated=false — пустая база.</summary>
    public async Task<NpgsqlDataSource> CreateDatabaseAsync(bool migrated = true)
    {
        var name = $"t_{Interlocked.Increment(ref _dbCounter)}";
        await ExecAsync("postgres", $"create database {name} template {(migrated ? "signa_template" : "template0")}");
        return NpgsqlDataSource.Create(Postgres.ConnectionString(name));
    }

    public async Task ExecAsync(string db, string sql)
    {
        await using var c = new NpgsqlConnection(Postgres.ConnectionString(db));
        await c.OpenAsync();
        await using var cmd = new NpgsqlCommand(sql, c);
        await cmd.ExecuteNonQueryAsync();
    }

    public async Task DisposeAsync()
    {
        NpgsqlConnection.ClearAllPools();
        await Postgres.StopAsync();
        TestPaths.TryDelete(_root);
    }
}

/// <summary>Замеры: свой PostgreSQL и без параллельных тестов.</summary>
[CollectionDefinition(Name, DisableParallelization = true)]
public sealed class PerfCollection : ICollectionFixture<PostgresFixture>
{
    public const string Name = "perf";
}

/// <summary>Тесты, которые поднимают службу целиком: по одной за раз (Serilog в службе — общий на процесс).</summary>
[CollectionDefinition(Name)]
public sealed class ServiceCollection
{
    public const string Name = "service";
}

[CollectionDefinition(Name)]
public sealed class PgCollection : ICollectionFixture<PostgresFixture>
{
    public const string Name = "pg";
}
