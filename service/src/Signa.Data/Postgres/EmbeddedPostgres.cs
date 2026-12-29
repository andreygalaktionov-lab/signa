using System.Security.Cryptography;
using Microsoft.Extensions.Logging;
using Npgsql;

namespace Signa.Data.Postgres;

/// <summary>Ошибка встроенного PostgreSQL с понятным текстом для журнала и /health.</summary>
public sealed class EmbeddedPostgresException(string message, Exception? inner = null) : Exception(message, inner);

/// <summary>
/// Встроенный экземпляр PostgreSQL: initdb при первом запуске, pg_ctl start/stop, ожидание готовности.
/// Тот же механизм используют установщик и тесты (ADR-0002).
/// </summary>
public sealed class EmbeddedPostgres(PostgresOptions options, ILogger<EmbeddedPostgres> logger)
{
    private static readonly TimeSpan UtilTimeout = TimeSpan.FromMinutes(5);

    public PostgresOptions Options => options;

    public bool IsInitialized => File.Exists(Path.Combine(options.DataDir, "PG_VERSION"));

    private string Exe(string name) => Path.Combine(options.BinDir, name + ".exe");

    /// <summary>Строка подключения к базе службы (или к другой базе того же экземпляра).</summary>
    public string ConnectionString(string? database = null) => new NpgsqlConnectionStringBuilder
    {
        Host = "127.0.0.1",
        Port = options.Port,
        Username = options.Superuser,
        Password = ReadPassword(),
        Database = database ?? options.Database,
        // Без пула для служебных подключений на старте; пул настраивает NpgsqlDataSource.
        Timeout = 5,
    }.ConnectionString;

    public void ValidateBinaries()
    {
        foreach (var name in new[] { "initdb", "pg_ctl", "postgres", "pg_dump", "pg_restore" })
        {
            if (!File.Exists(Exe(name)))
                throw new EmbeddedPostgresException(
                    $"PostgreSQL binaries not found: '{Exe(name)}' is missing. " +
                    "Check Signa:Postgres:BinDir in appsettings.json (see service/README.md).");
        }
    }

    /// <summary>
    /// Создаёт кластер, если его ещё нет. initdb пишет во временную папку, которая переименовывается
    /// только после успеха: прерванный initdb не оставит полуготовый кластер.
    /// </summary>
    public async Task InitializeAsync(CancellationToken ct = default)
    {
        ValidateBinaries();
        if (IsInitialized) return;

        var password = EnsurePassword();
        var tmpDir = options.DataDir.TrimEnd('\\', '/') + ".init-tmp";
        if (Directory.Exists(tmpDir)) Directory.Delete(tmpDir, recursive: true);
        if (Directory.Exists(options.DataDir) && Directory.EnumerateFileSystemEntries(options.DataDir).Any())
            throw new EmbeddedPostgresException(
                $"Data directory '{options.DataDir}' is not empty but has no PG_VERSION. Move it away and restart.");
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(tmpDir))!);

        var pwFile = Path.Combine(Path.GetDirectoryName(options.PasswordFile)!, "initdb-pw.tmp");
        await File.WriteAllTextAsync(pwFile, password, ct);
        try
        {
            logger.LogInformation("Initializing PostgreSQL cluster in {DataDir}", options.DataDir);
            var r = await ProcessRunner.RunAsync(Exe("initdb"),
            [
                "-D", tmpDir,
                "-U", options.Superuser,
                "--pwfile=" + pwFile,
                "-A", "scram-sha-256",
                "-E", "UTF8",
                // Локаль C + ICU: одинаковое поведение на любой Windows (без "Russian_Russia.1251"),
                // корректные lower()/upper() для кириллицы и узбекской латиницы.
                "--locale=C",
                "--locale-provider=icu",
                "--icu-locale=und",
                "--no-instructions",
            ], null, UtilTimeout, ct);
            if (r.ExitCode != 0)
                throw new EmbeddedPostgresException($"initdb failed (exit {r.ExitCode}): {r.Output.Trim()}");

            await File.AppendAllTextAsync(Path.Combine(tmpDir, "postgresql.conf"),
                """

                # --- Signa ---
                # Порт и адрес передаются при каждом запуске из appsettings.json (одно место настройки).
                logging_collector = on
                log_directory = 'log'
                log_filename = 'postgresql-%a.log'
                log_truncate_on_rotation = on
                log_rotation_age = 1d
                log_rotation_size = 0
                log_min_duration_statement = 1000
                lc_messages = 'C'

                """, ct);
            if (Directory.Exists(options.DataDir)) Directory.Delete(options.DataDir);
            Directory.Move(tmpDir, options.DataDir);
            logger.LogInformation("PostgreSQL cluster initialized");
        }
        finally
        {
            File.Delete(pwFile);
            if (Directory.Exists(tmpDir))
                try { Directory.Delete(tmpDir, recursive: true); } catch { /* не мешает следующему запуску */ }
        }
    }

    public async Task<bool> IsRunningAsync(CancellationToken ct = default)
    {
        // pg_ctl status: 0 — работает, 3 — не работает, 4 — нет кластера.
        var r = await ProcessRunner.RunAsync(Exe("pg_ctl"), ["status", "-D", options.DataDir], null, UtilTimeout, ct);
        return r.ExitCode == 0;
    }

    /// <summary>Запуск и ожидание готовности. Экземпляр, оставшийся после аварийного завершения службы, перезапускается.</summary>
    public async Task StartAsync(CancellationToken ct = default)
    {
        ValidateBinaries();
        if (!IsInitialized)
            throw new EmbeddedPostgresException($"PostgreSQL cluster is not initialized in '{options.DataDir}'");

        if (await IsRunningAsync(ct))
        {
            logger.LogWarning("PostgreSQL is already running in {DataDir} (left from previous run), restarting", options.DataDir);
            await StopAsync(ct);
        }

        logger.LogInformation("Starting PostgreSQL on 127.0.0.1:{Port}", options.Port);
        var exit = await ProcessRunner.RunDetachedOutputAsync(Exe("pg_ctl"),
        [
            "start", "-D", options.DataDir, "-w",
            "-t", ((int)options.StartTimeout.TotalSeconds).ToString(),
            "-l", Path.Combine(options.DataDir, "pg_ctl.log"),
            // idle_in_transaction_session_timeout: забытая открытая транзакция не держит границу синхронизации (ADR-0006).
            "-o", $"-p {options.Port} -c listen_addresses=127.0.0.1 -c idle_in_transaction_session_timeout=60s",
        ], options.StartTimeout + TimeSpan.FromSeconds(10), ct);
        if (exit != 0)
            throw new EmbeddedPostgresException(
                $"PostgreSQL did not start (pg_ctl exit {exit}). Port {options.Port} may be busy. " +
                $"Details: {Path.Combine(options.DataDir, "pg_ctl.log")}");

        await WaitReadyAsync(ct);
        await EnsureDatabaseAsync(ct);
        logger.LogInformation("PostgreSQL is ready");
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        if (!IsInitialized || !await IsRunningAsync(ct)) return;
        logger.LogInformation("Stopping PostgreSQL");
        var r = await ProcessRunner.RunAsync(Exe("pg_ctl"),
            ["stop", "-D", options.DataDir, "-m", "fast", "-w", "-t", "60"], null, TimeSpan.FromSeconds(70), ct);
        if (r.ExitCode != 0 && await IsRunningAsync(ct))
            throw new EmbeddedPostgresException($"pg_ctl stop failed (exit {r.ExitCode}): {r.Output.Trim()}");
    }

    /// <summary>Резервная копия базы в формате pg_dump -Fc.</summary>
    public async Task DumpAsync(string database, string file, CancellationToken ct = default)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(file))!);
        var tmp = file + ".part";
        var r = await ProcessRunner.RunAsync(Exe("pg_dump"),
        [
            "-h", "127.0.0.1", "-p", options.Port.ToString(), "-U", options.Superuser,
            "-Fc", "-f", tmp, database,
        ], new Dictionary<string, string> { ["PGPASSWORD"] = ReadPassword() }, TimeSpan.FromHours(1), ct);
        if (r.ExitCode != 0)
        {
            File.Delete(tmp);
            throw new EmbeddedPostgresException($"pg_dump failed (exit {r.ExitCode}): {r.Output.Trim()}");
        }
        File.Move(tmp, file, overwrite: true);
    }

    /// <summary>Разворачивает копию pg_dump -Fc в пустую базу: целиком или никак.</summary>
    public async Task RestoreAsync(string database, string file, CancellationToken ct = default)
    {
        var r = await ProcessRunner.RunAsync(Exe("pg_restore"),
        [
            "-h", "127.0.0.1", "-p", options.Port.ToString(), "-U", options.Superuser,
            "-d", database, "--no-owner", "--no-privileges", "--exit-on-error", "--single-transaction", file,
        ], new Dictionary<string, string> { ["PGPASSWORD"] = ReadPassword() }, TimeSpan.FromHours(1), ct);
        if (r.ExitCode != 0)
            throw new EmbeddedPostgresException($"pg_restore failed (exit {r.ExitCode}): {r.Output.Trim()}");
    }

    private async Task WaitReadyAsync(CancellationToken ct)
    {
        var deadline = DateTime.UtcNow + options.StartTimeout;
        while (true)
        {
            try
            {
                await using var c = new NpgsqlConnection(ConnectionString("postgres"));
                await c.OpenAsync(ct);
                return;
            }
            catch (Exception e) when (e is NpgsqlException or System.Net.Sockets.SocketException or TimeoutException)
            {
                if (DateTime.UtcNow > deadline)
                    throw new EmbeddedPostgresException("PostgreSQL started but does not accept connections", e);
                await Task.Delay(200, ct);
            }
        }
    }

    private async Task EnsureDatabaseAsync(CancellationToken ct)
    {
        await using var c = new NpgsqlConnection(ConnectionString("postgres"));
        await c.OpenAsync(ct);
        await using var check = new NpgsqlCommand("select 1 from pg_database where datname = $1", c);
        check.Parameters.Add(new NpgsqlParameter { Value = options.Database });
        if (await check.ExecuteScalarAsync(ct) != null) return;
        logger.LogInformation("Creating database {Database}", options.Database);
        await using var create = new NpgsqlCommand($"create database \"{options.Database.Replace("\"", "\"\"")}\"", c);
        await create.ExecuteNonQueryAsync(ct);
    }

    private string EnsurePassword()
    {
        if (File.Exists(options.PasswordFile)) return ReadPassword();
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(options.PasswordFile))!);
        var pw = Convert.ToBase64String(RandomNumberGenerator.GetBytes(24)).Replace('+', '-').Replace('/', '_');
        File.WriteAllText(options.PasswordFile, pw);
        return pw;
    }

    private string ReadPassword()
    {
        if (!File.Exists(options.PasswordFile))
            throw new EmbeddedPostgresException($"Password file '{options.PasswordFile}' is missing");
        return File.ReadAllText(options.PasswordFile).Trim();
    }
}
