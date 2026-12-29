using System.Globalization;
using System.Text.Json;
using Npgsql;
using Signa.Data.Migrations;
using Signa.Data.Postgres;
using Signa.Data.Sync;
using Signa.Service.Api;
using Signa.Service.Panel;

namespace Signa.Service.Hosting;

public sealed record BackupFile(string Name, DateTime CreatedUtc, long Size);

public sealed class BackupException(string key, string? details = null) : Exception(details ?? key)
{
    /// <summary>Ключ словаря панели.</summary>
    public string Key => key;
}

/// <summary>
/// Резервные копии базы (ADR-0011): раз в сутки, 14 последних, по желанию — ещё и во вторую папку (другой диск), и
/// восстановление из копии, в том числе с другого компьютера.
/// </summary>
public sealed class Backups(
    EmbeddedPostgres postgres, Database database, SignaOptions options, IMigrationSource migrations, DeviceAuth devices,
    ILoggerFactory loggerFactory, ILogger<Backups> logger)
{
    public const int Keep = 14;
    public const string DailyPrefix = "signa-";
    public static readonly TimeSpan Every = TimeSpan.FromHours(24);
    private const string RestoreDatabase = "signa_restore";

    private readonly SemaphoreSlim _gate = new(1, 1);
    private string ConfigFile => Path.Combine(options.ResolvedDataRoot, "backup.json");

    public string Dir => options.BackupDir;
    /// <summary>Почему не удалась последняя копия; null — удалась.</summary>
    public string? LastError { get; private set; }
    /// <summary>Почему копия не легла во вторую папку; null — всё в порядке.</summary>
    public string? SecondError { get; private set; }

    /// <summary>Вторая папка. Хранится файлом рядом с данными: таблица setting уходит на ТСД.</summary>
    public string? SecondDir
    {
        get
        {
            try { return File.Exists(ConfigFile) ? JsonSerializer.Deserialize<Config>(File.ReadAllText(ConfigFile))?.SecondDir : null; }
            catch (Exception e) when (e is IOException or JsonException or UnauthorizedAccessException) { return null; }
        }
    }

    private sealed record Config(string? SecondDir);

    public List<BackupFile> List() => List(Dir);

    private static List<BackupFile> List(string dir) => !Directory.Exists(dir) ? [] :
        new DirectoryInfo(dir).GetFiles("*.dump").Select(f => new BackupFile(f.Name, f.LastWriteTimeUtc, f.Length))
            .OrderByDescending(f => f.CreatedUtc).ThenByDescending(f => f.Name, StringComparer.Ordinal).ToList();

    public BackupFile? Last => List().FirstOrDefault(IsRegular);

    private static bool IsRegular(BackupFile f) => f.Name.StartsWith(DailyPrefix, StringComparison.Ordinal);

    /// <summary>Пора: копии нет или ей больше суток. Копия «из будущего» (часы перевели) тоже не считается свежей.</summary>
    internal static bool IsDue(DateTime? lastUtc, DateTime nowUtc) => lastUtc is not { } l || (nowUtc - l).Duration() >= Every;

    public bool Due => IsDue(Last?.CreatedUtc, DateTime.UtcNow);

    /// <summary>Полный путь копии из списка; чужие имена и пути не принимаются.</summary>
    public string? Find(string? name) => List().Any(f => f.Name == name) ? Path.Combine(Dir, name!) : null;

    public async Task<string> CreateAsync(CancellationToken ct)
    {
        if (database.Stage != DatabaseStage.Ready) throw new BackupException("db.wait");
        if (!await _gate.WaitAsync(0, ct)) throw new BackupException("bak.busy");
        try
        {
            var file = await DumpAsync(DailyPrefix, ct);
            LastError = null;
            Prune(Dir);
            CopyToSecond(file);
            return Path.GetFileName(file);
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            LastError = e.Message;
            throw;
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task<string> DumpAsync(string prefix, CancellationToken ct)
    {
        var file = NewFile(prefix);
        await postgres.DumpAsync(postgres.Options.Database, file, ct);
        logger.LogInformation("Backup created: {File}, {Size} bytes", file, new FileInfo(file).Length);
        return file;
    }

    private string NewFile(string prefix) =>
        Path.Combine(Dir, prefix + DateTime.Now.ToString("yyyyMMdd-HHmmss-fff", CultureInfo.InvariantCulture) + ".dump");

    /// <summary>Лишние ежедневные копии. Копии перед обновлением, перед восстановлением и загруженные не трогаем.</summary>
    private void Prune(string dir)
    {
        foreach (var old in List(dir).Where(IsRegular).Skip(Keep))
        {
            try { File.Delete(Path.Combine(dir, old.Name)); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { logger.LogWarning(e, "Cannot delete old backup {File}", old.Name); }
        }
    }

    private void CopyToSecond(string file)
    {
        SecondError = null;
        if (SecondDir is not { } dir) return;
        try
        {
            Directory.CreateDirectory(dir);
            var target = Path.Combine(dir, Path.GetFileName(file));
            File.Copy(file, target + ".part", overwrite: true);
            File.Move(target + ".part", target, overwrite: true);
            Prune(dir);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
            SecondError = e.Message;
            logger.LogWarning(e, "Backup was not copied to the second folder {Dir}", dir);
        }
    }

    /// <summary>Вторая папка: проверяется записью, чтобы ошибка была видна сразу, а не в день аварии. Пусто — не нужна.</summary>
    public void SetSecondDir(string? dir)
    {
        dir = dir?.Trim().Trim('"');
        if (string.IsNullOrEmpty(dir)) dir = null;
        else
        {
            try
            {
                if (!Path.IsPathFullyQualified(dir)) throw new BackupException("bak.second.path");
                dir = Path.TrimEndingDirectorySeparator(Path.GetFullPath(dir));
                if (string.Equals(dir, Path.GetFullPath(Dir), StringComparison.OrdinalIgnoreCase)) throw new BackupException("bak.second.same");
                Directory.CreateDirectory(dir);
                var probe = Path.Combine(dir, "signa-check.tmp");
                File.WriteAllText(probe, "Signa");
                File.Delete(probe);
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
            {
                throw new BackupException("bak.second.denied", e.Message);
            }
        }
        var tmp = ConfigFile + ".tmp";
        File.WriteAllText(tmp, JsonSerializer.Serialize(new Config(dir)));
        File.Move(tmp, ConfigFile, overwrite: true);
        SecondError = null;
    }

    /// <summary>Копия с флешки или другого компьютера — в общий список.</summary>
    public async Task<string> UploadAsync(Stream content, CancellationToken ct)
    {
        Directory.CreateDirectory(Dir);
        var file = NewFile("uploaded-");
        var tmp = file + ".part";
        try
        {
            await using (var f = File.Create(tmp)) await content.CopyToAsync(f, ct);
            var head = new byte[5];
            await using (var f = File.OpenRead(tmp))
                if (await f.ReadAtLeastAsync(head, 5, throwOnEndOfStream: false, ct) < 5 || !head.AsSpan().SequenceEqual("PGDMP"u8))
                    throw new BackupException("bak.bad_file");
            File.Move(tmp, file);
            return Path.GetFileName(file);
        }
        finally
        {
            File.Delete(tmp);
        }
    }

    /// <summary>
    /// Восстановление. Копия разворачивается в отдельную базу и проверяется; рабочая подменяется одной транзакцией в самом
    /// конце, поэтому любая ошибка до этого ничего не меняет. На это время служба отвечает ТСД «база запускается», сканы
    /// ждут на ТСД. Перед заменой делается копия текущей базы.
    /// </summary>
    public async Task RestoreAsync(string name)
    {
        var file = Find(name) ?? throw new BackupException("bak.not_found");
        if (!await _gate.WaitAsync(0)) throw new BackupException("bak.busy");
        try
        {
            if (database.DataSource is not { } live) throw new BackupException("db.wait");
            database.SetRestoring();
            try
            {
                logger.LogWarning("Restoring database from {File}", name);
                await DisconnectAsync(postgres.Options.Database);
                await DumpAsync("before-restore-", CancellationToken.None);
                await UnpackAsync(file);
                await DisconnectAsync(postgres.Options.Database);
                await SwapAsync();
                logger.LogWarning("Database restored from {File}", name);
            }
            finally
            {
                live.Clear();
                devices.ForgetAll();
                PanelTime.Invalidate();
                database.SetReady(live);
            }
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task UnpackAsync(string file)
    {
        await AdminAsync($"drop database if exists {RestoreDatabase} with (force)");
        await AdminAsync($"create database {RestoreDatabase} template template0");
        try
        {
            try { await postgres.RestoreAsync(RestoreDatabase, file); }
            catch (EmbeddedPostgresException e) { throw new BackupException("bak.bad_file", e.Message); }

            await using var ds = NpgsqlDataSource.Create(new NpgsqlConnectionStringBuilder(postgres.ConnectionString(RestoreDatabase)) { Pooling = false });
            await using (var c = await ds.OpenConnectionAsync())
            await using (var cmd = new NpgsqlCommand("select to_regclass('public.schema_migration') is not null and to_regclass('public.scan_event') is not null", c))
                if (!(bool)(await cmd.ExecuteScalarAsync())!) throw new BackupException("bak.bad_file", "not a Signa database");
            try { await new MigrationRunner(ds, migrations, loggerFactory.CreateLogger<MigrationRunner>()).MigrateAsync(); }
            catch (MigrationException e) { throw new BackupException("bak.newer", e.Message); }
            await ChangeFeed.ResetAsync(ds);
        }
        catch
        {
            await AdminAsync($"drop database if exists {RestoreDatabase} with (force)");
            throw;
        }
    }

    private async Task SwapAsync()
    {
        var db = Quote(postgres.Options.Database);
        const string old = "signa_replaced";
        await AdminAsync($"drop database if exists {old} with (force)");
        await using (var c = new NpgsqlConnection(postgres.ConnectionString("postgres")))
        {
            await c.OpenAsync();
            await using var tx = await c.BeginTransactionAsync();
            foreach (var sql in new[] { $"alter database {db} rename to {old}", $"alter database {RestoreDatabase} rename to {db}" })
                await using (var cmd = new NpgsqlCommand(sql, c, tx)) await cmd.ExecuteNonQueryAsync();
            await tx.CommitAsync();
        }
        // Прежняя база сохранена копией before-restore.
        try { await AdminAsync($"drop database if exists {old} with (force)"); }
        catch (NpgsqlException e) { logger.LogWarning(e, "Cannot drop the replaced database"); }
    }

    private async Task DisconnectAsync(string db)
    {
        await using var c = new NpgsqlConnection(postgres.ConnectionString("postgres"));
        await c.OpenAsync();
        await using var cmd = new NpgsqlCommand("select pg_terminate_backend(pid, 5000) from pg_stat_activity where datname = $1", c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = db });
        await cmd.ExecuteNonQueryAsync();
    }

    private async Task AdminAsync(string sql)
    {
        await using var c = new NpgsqlConnection(postgres.ConnectionString("postgres"));
        await c.OpenAsync();
        await using var cmd = new NpgsqlCommand(sql, c) { CommandTimeout = 120 };
        await cmd.ExecuteNonQueryAsync();
    }

    private static string Quote(string id) => "\"" + id.Replace("\"", "\"\"") + "\"";
}

/// <summary>
/// Расписание: не «в 3 часа ночи» — складские компьютеры на ночь выключают, — а как только последней копии больше суток.
/// pg_dump читает снимок и работе ТСД не мешает.
/// </summary>
public sealed class BackupSchedule(Backups backups, Database database, ILogger<BackupSchedule> logger) : BackgroundService
{
    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        try
        {
            while (true)
            {
                var ready = database.Stage == DatabaseStage.Ready;
                if (ready && backups.Due)
                {
                    try { await backups.CreateAsync(stoppingToken); }
                    catch (Exception e) when (e is not OperationCanceledException) { logger.LogError(e, "Scheduled backup failed"); }
                }
                await Task.Delay(ready ? TimeSpan.FromMinutes(10) : TimeSpan.FromSeconds(5), stoppingToken);
            }
        }
        catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
        {
        }
    }
}
