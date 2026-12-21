namespace Signa.Data.Postgres;

/// <summary>Параметры встроенного экземпляра PostgreSQL.</summary>
public sealed class PostgresOptions
{
    /// <summary>Папка с initdb.exe, pg_ctl.exe, postgres.exe, pg_dump.exe.</summary>
    public required string BinDir { get; init; }

    /// <summary>Папка кластера (создаётся initdb при первом запуске).</summary>
    public required string DataDir { get; init; }

    /// <summary>Файл с паролем суперпользователя (создаётся при первом запуске, вне git).</summary>
    public required string PasswordFile { get; init; }

    /// <summary>Порт на 127.0.0.1. Наружу PostgreSQL не слушает (ADR-0001).</summary>
    public int Port { get; init; } = 7432;

    public string Superuser { get; init; } = "signa";

    public string Database { get; init; } = "signa";

    public TimeSpan StartTimeout { get; init; } = TimeSpan.FromSeconds(60);
}
