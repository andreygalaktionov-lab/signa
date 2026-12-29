using Npgsql;
using Signa.Data.Migrations;
using Signa.Data.Postgres;

namespace Signa.Service.Hosting;

public enum DatabaseStage { Starting, Ready, Failed }

/// <summary>Состояние базы для /health и панели. Источник подключений появляется, когда база готова.</summary>
public sealed class Database
{
    private volatile NpgsqlDataSource? _dataSource;

    public DatabaseStage Stage { get; private set; } = DatabaseStage.Starting;
    public string? Error { get; private set; }
    public int TargetSchemaVersion { get; set; }

    public NpgsqlDataSource? DataSource => _dataSource;

    internal void SetReady(NpgsqlDataSource ds)
    {
        _dataSource = ds;
        Error = null;
        Stage = DatabaseStage.Ready;
    }

    /// <summary>База подменяется копией: для ТСД и панели — «запускается», сканы ждут на ТСД.</summary>
    internal void SetRestoring()
    {
        Stage = DatabaseStage.Starting;
        _dataSource = null;
    }

    internal void SetFailed(string error)
    {
        Error = error;
        Stage = DatabaseStage.Failed;
    }
}

/// <summary>
/// Поднимает встроенный PostgreSQL и накатывает миграции в фоне, чтобы служба сразу ответила диспетчеру служб Windows,
/// а /health и панель показывали «запускается» или причину ошибки. При остановке службы останавливает PostgreSQL.
/// </summary>
public sealed class DatabaseBootstrapper(
    EmbeddedPostgres postgres,
    Database database,
    SignaOptions options,
    IMigrationSource migrations,
    ILoggerFactory loggerFactory,
    ILogger<DatabaseBootstrapper> logger) : BackgroundService
{
    private NpgsqlDataSource? _ds;

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        try
        {
            await postgres.InitializeAsync(stoppingToken);
            await postgres.StartAsync(stoppingToken);

            var builder = new NpgsqlDataSourceBuilder(postgres.ConnectionString());
            builder.ConnectionStringBuilder.Pooling = true;
            builder.ConnectionStringBuilder.MaxPoolSize = 100;
            builder.UseLoggerFactory(loggerFactory);
            _ds = builder.Build();

            var runner = new MigrationRunner(_ds, migrations, loggerFactory.CreateLogger<MigrationRunner>());
            database.TargetSchemaVersion = runner.TargetVersion;
            await runner.MigrateAsync(BackupBeforeMigrationAsync, stoppingToken);
            database.SetReady(_ds);
            logger.LogInformation("Database ready");
        }
        catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
        {
        }
        catch (Exception e)
        {
            logger.LogError(e, "Database startup failed");
            database.SetFailed(e.Message);
        }
    }

    /// <summary>Бэкап перед миграциями существующей базы (ADR-0001). Не получилось — миграции не идут.</summary>
    private async Task BackupBeforeMigrationAsync(int from, int to, CancellationToken ct)
    {
        if (from == 0) return; // пустая база, беречь нечего
        var file = Path.Combine(options.BackupDir, $"pre-migrate-v{from:D4}-to-v{to:D4}-{DateTime.Now:yyyyMMdd-HHmmss}.dump");
        logger.LogInformation("Backing up database before migration to {File}", file);
        await postgres.DumpAsync(postgres.Options.Database, file, ct);
    }

    public override async Task StopAsync(CancellationToken cancellationToken)
    {
        await base.StopAsync(cancellationToken);
        if (_ds != null) await _ds.DisposeAsync();
        try
        {
            await postgres.StopAsync(CancellationToken.None);
        }
        catch (Exception e)
        {
            logger.LogError(e, "Failed to stop PostgreSQL");
        }
    }
}
