using System.Diagnostics;
using Dapper;
using Microsoft.Extensions.Logging;
using Npgsql;

namespace Signa.Data.Migrations;

public sealed class MigrationException(string message, Exception? inner = null) : Exception(message, inner);

public sealed record MigrationStatus(int CurrentVersion, int TargetVersion, IReadOnlyList<Migration> Pending);

/// <summary>
/// Накат пронумерованных миграций. Каждая миграция — в своей транзакции вместе с записью в schema_migration:
/// остановка посреди миграции откатывает её целиком. Параллельный запуск двух экземпляров исключён
/// advisory-блокировкой. Повторный запуск без новых миграций ничего не меняет.
/// </summary>
public sealed class MigrationRunner(NpgsqlDataSource dataSource, IMigrationSource source, ILogger<MigrationRunner> logger)
{
    // Произвольная константа ключа advisory-блокировки ("Sgna").
    private const long LockKey = 0x53676E61;

    private const string CreateTableSql = """
        create table if not exists schema_migration (
            version     int primary key,
            name        text not null,
            checksum    text not null,
            applied_at  timestamptz not null default now(),
            duration_ms int not null
        )
        """;

    public int TargetVersion => source.Load().LastOrDefault()?.Version ?? 0;

    public async Task<MigrationStatus> GetStatusAsync(CancellationToken ct = default)
    {
        await using var c = await dataSource.OpenConnectionAsync(ct);
        return await GetStatusAsync(c, ct);
    }

    /// <param name="beforeApply">Вызывается до первой миграции, если есть что накатывать (бэкап). Аргументы: текущая и целевая версии.</param>
    public async Task<MigrationStatus> MigrateAsync(Func<int, int, CancellationToken, Task>? beforeApply = null, CancellationToken ct = default)
    {
        await using var c = await dataSource.OpenConnectionAsync(ct);
        await c.ExecuteAsync(new CommandDefinition("select pg_advisory_lock(@k)", new { k = LockKey }, cancellationToken: ct));
        try
        {
            await c.ExecuteAsync(new CommandDefinition(CreateTableSql, cancellationToken: ct));
            var status = await GetStatusAsync(c, ct);
            if (status.Pending.Count == 0)
            {
                logger.LogInformation("Database schema is up to date (version {Version})", status.CurrentVersion);
                return status;
            }

            if (beforeApply != null) await beforeApply(status.CurrentVersion, status.TargetVersion, ct);

            foreach (var m in status.Pending)
            {
                var sw = Stopwatch.StartNew();
                logger.LogInformation("Applying migration {Version} {Name}", m.Version, m.Name);
                await using var tx = await c.BeginTransactionAsync(ct);
                try
                {
                    await using (var cmd = new NpgsqlCommand(m.Sql, c, tx))
                    {
                        cmd.CommandTimeout = 0; // миграция данных может идти долго
                        await cmd.ExecuteNonQueryAsync(ct);
                    }
                    await c.ExecuteAsync(new CommandDefinition(
                        "insert into schema_migration(version, name, checksum, duration_ms) values (@v, @n, @c, @d)",
                        new { v = m.Version, n = m.Name, c = m.Checksum, d = (int)sw.ElapsedMilliseconds }, tx, cancellationToken: ct));
                    await tx.CommitAsync(ct);
                }
                catch (Exception e) when (e is not OperationCanceledException)
                {
                    await tx.RollbackAsync(CancellationToken.None);
                    throw new MigrationException($"Migration {m.Version:D4}_{m.Name} failed and was rolled back: {e.Message}", e);
                }
                logger.LogInformation("Migration {Version} applied in {Ms} ms", m.Version, sw.ElapsedMilliseconds);
            }
            return await GetStatusAsync(c, ct);
        }
        finally
        {
            // Блокировка сессионная: если соединение уже разорвано, она снята вместе с ним.
            try { await c.ExecuteAsync(new CommandDefinition("select pg_advisory_unlock(@k)", new { k = LockKey })); }
            catch (Exception e) when (e is NpgsqlException or InvalidOperationException) { }
        }
    }

    private async Task<MigrationStatus> GetStatusAsync(NpgsqlConnection c, CancellationToken ct)
    {
        var all = source.Load();
        var target = all.LastOrDefault()?.Version ?? 0;
        var exists = await c.ExecuteScalarAsync<bool>(new CommandDefinition(
            "select to_regclass('schema_migration') is not null", cancellationToken: ct));
        if (!exists) return new MigrationStatus(0, target, all);

        var applied = (await c.QueryAsync<(int Version, string Name, string Checksum)>(new CommandDefinition(
            "select version, name, checksum from schema_migration order by version", cancellationToken: ct))).ToList();
        var known = all.ToDictionary(m => m.Version);
        foreach (var a in applied)
        {
            if (!known.TryGetValue(a.Version, out var m))
                throw new MigrationException(
                    $"Database has migration {a.Version} ({a.Name}) unknown to this service version. " +
                    "The database is newer than the service: install the newer service version or restore a backup.");
            if (m.Checksum != a.Checksum)
                throw new MigrationException(
                    $"Migration {a.Version} ({a.Name}) was changed after it had been applied. Applied migrations must not be edited.");
        }
        var appliedSet = applied.Select(a => a.Version).ToHashSet();
        var current = applied.Count == 0 ? 0 : applied[^1].Version;
        return new MigrationStatus(current, target, all.Where(m => !appliedSet.Contains(m.Version)).ToList());
    }
}
