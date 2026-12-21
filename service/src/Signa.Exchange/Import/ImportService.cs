using System.Security.Cryptography;
using System.Text.Json;
using Npgsql;
using NpgsqlTypes;
using Signa.Exchange.Excel;

namespace Signa.Exchange.Import;

/// <summary>Загруженный файл: SHA-256 содержимого (ключ идемпотентности) и исходное имя.</summary>
public sealed record StoredFile(string Sha256, string FileName, string Path);

public sealed record BatchInfo(ImportKind Kind, string FileName, int Rows, DateTimeOffset At, IReadOnlyDictionary<string, int> Counts);

/// <summary>
/// Загрузка Excel: файл сохраняется в папку входящих под своим SHA-256, предпросмотр — та же загрузка в транзакции
/// с откатом (то, что показано, и есть то, что применится), применение — в одной транзакции вместе с записью
/// в inbox_batch: тот же файл второй раз ничего не меняет, даже если его отправили дважды одновременно.
/// </summary>
public sealed class ImportService(NpgsqlDataSource dataSource, string inboxDir)
{
    public static readonly string[] Extensions = [".xlsx", ".xlsm", ".xls", ".xlsb", ".csv", ".txt"];

    /// <summary>Сколько хранить загруженные файлы (для предпросмотра и «файла с пометками»).</summary>
    private static readonly TimeSpan Keep = TimeSpan.FromDays(30);

    public async Task<StoredFile> StoreAsync(Stream content, string fileName, CancellationToken ct = default)
    {
        var ext = System.IO.Path.GetExtension(fileName).ToLowerInvariant();
        if (!Extensions.Contains(ext)) throw new ImportFileException("err.file", fileName);
        Directory.CreateDirectory(inboxDir);
        Cleanup();

        var tmp = System.IO.Path.Combine(inboxDir, $"upload-{Guid.NewGuid():N}.tmp");
        string sha;
        await using (var f = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920, useAsync: true))
        using (var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
        {
            var buf = new byte[81920];
            int n;
            while ((n = await content.ReadAsync(buf, ct)) > 0)
            {
                hash.AppendData(buf, 0, n);
                await f.WriteAsync(buf.AsMemory(0, n), ct);
            }
            sha = Convert.ToHexStringLower(hash.GetHashAndReset());
        }
        var path = System.IO.Path.Combine(inboxDir, sha + ext);
        if (File.Exists(path)) File.Delete(tmp);
        else File.Move(tmp, path);
        await File.WriteAllTextAsync(System.IO.Path.Combine(inboxDir, sha + ".name"), System.IO.Path.GetFileName(fileName), ct);
        return new StoredFile(sha, System.IO.Path.GetFileName(fileName), path);
    }

    public StoredFile? Find(string? sha)
    {
        if (sha is not { Length: 64 } || !sha.All(char.IsAsciiHexDigitLower)) return null;
        foreach (var ext in Extensions)
        {
            var p = System.IO.Path.Combine(inboxDir, sha + ext);
            if (!File.Exists(p)) continue;
            var namePath = System.IO.Path.Combine(inboxDir, sha + ".name");
            return new StoredFile(sha, File.Exists(namePath) ? File.ReadAllText(namePath) : sha + ext, p);
        }
        return null;
    }

    private void Cleanup()
    {
        try
        {
            foreach (var f in Directory.EnumerateFiles(inboxDir))
                if (File.GetLastWriteTimeUtc(f) < DateTime.UtcNow - Keep) File.Delete(f);
        }
        catch (IOException) { /* чистка не мешает загрузке */ }
    }

    public Task<ImportReport> PreviewAsync(ImportKind kind, StoredFile file, ImportOptions options, CancellationToken ct = default) =>
        RunAsync(kind, file, options, commit: false, ct);

    public Task<ImportReport> CommitAsync(ImportKind kind, StoredFile file, ImportOptions options, CancellationToken ct = default) =>
        RunAsync(kind, file, options, commit: true, ct);

    private async Task<ImportReport> RunAsync(ImportKind kind, StoredFile file, ImportOptions options, bool commit, CancellationToken ct)
    {
        var report = new ImportReport { Kind = kind, Sha256 = file.Sha256, FileName = file.FileName };
        var hash = Convert.FromHexString(file.Sha256);
        await using var c = await dataSource.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);

        if (commit)
        {
            // Первым делом — запись о файле: параллельная отправка того же файла ждёт здесь и получает «уже загружен».
            await using var cmd = ImportSql.Command("""
                insert into inbox_batch (kind, file_sha256, file_name) values ($1, $2, $3)
                on conflict (kind, file_sha256) where file_sha256 is not null do nothing returning id
                """, c);
            cmd.Parameters.Add(new NpgsqlParameter { Value = kind.BatchKind() });
            cmd.Parameters.Add(new NpgsqlParameter { Value = hash, NpgsqlDbType = NpgsqlDbType.Bytea });
            cmd.Parameters.Add(new NpgsqlParameter { Value = file.FileName });
            if (await cmd.ExecuteScalarAsync(ct) == null)
            {
                await tx.RollbackAsync(ct);
                return await MarkLoadedAsync(report, hash, ct);
            }
        }
        else
        {
            await using var cmd = ImportSql.Command("select applied_at from inbox_batch where kind = $1 and file_sha256 = $2", c);
            cmd.Parameters.Add(new NpgsqlParameter { Value = kind.BatchKind() });
            cmd.Parameters.Add(new NpgsqlParameter { Value = hash, NpgsqlDbType = NpgsqlDbType.Bytea });
            if (await cmd.ExecuteScalarAsync(ct) is DateTime at)
            {
                report.AlreadyLoaded = true;
                report.LoadedAt = new DateTimeOffset(at, TimeSpan.Zero);
            }
        }

        try
        {
            using var reader = TableReader.Open(file.Path, kind == ImportKind.Items ? FileLayout.Items : FileLayout.Tasks, options.Lang);
            if (kind == ImportKind.Items) await ItemImport.RunAsync(c, reader, report, options, ct);
            else await TaskImport.RunAsync(c, reader, report, options, ct);
        }
        catch (ImportFileException e)
        {
            report.FileError = new RowError(0, e.Key, e.Args);
            await tx.RollbackAsync(ct);
            return report;
        }

        report.Errors.Sort((x, y) => x.Row.CompareTo(y.Row));
        if (!commit || !report.CanCommitAfterApply())
        {
            await tx.RollbackAsync(ct);
            return report;
        }

        await using (var cmd = ImportSql.Command("""
            update inbox_batch set rows = $3, summary = $4::jsonb, applied_at = now() where kind = $1 and file_sha256 = $2
            """, c))
        {
            cmd.Parameters.Add(new NpgsqlParameter { Value = kind.BatchKind() });
            cmd.Parameters.Add(new NpgsqlParameter { Value = hash, NpgsqlDbType = NpgsqlDbType.Bytea });
            cmd.Parameters.Add(new NpgsqlParameter { Value = report.Rows });
            cmd.Parameters.Add(new NpgsqlParameter { Value = JsonSerializer.Serialize(Summary(report)) });
            await cmd.ExecuteNonQueryAsync(ct);
        }
        await tx.CommitAsync(ct);
        report.Committed = true;
        return report;
    }

    private static Dictionary<string, int> Summary(ImportReport r)
    {
        var d = new Dictionary<string, int>(r.Counts) { ["rows"] = r.Rows, ["error_rows"] = r.ErrorRows, ["warnings"] = r.Warnings };
        return d;
    }

    private async Task<ImportReport> MarkLoadedAsync(ImportReport report, byte[] hash, CancellationToken ct)
    {
        await using var c = await dataSource.OpenConnectionAsync(ct);
        await using var cmd = ImportSql.Command("select applied_at from inbox_batch where kind = $1 and file_sha256 = $2", c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = report.Kind.BatchKind() });
        cmd.Parameters.Add(new NpgsqlParameter { Value = hash, NpgsqlDbType = NpgsqlDbType.Bytea });
        report.AlreadyLoaded = true;
        if (await cmd.ExecuteScalarAsync(ct) is DateTime at) report.LoadedAt = new DateTimeOffset(at, TimeSpan.Zero);
        return report;
    }

    /// <summary>Последние загрузки для панели.</summary>
    public async Task<IReadOnlyList<BatchInfo>> RecentAsync(int limit, CancellationToken ct = default)
    {
        await using var c = await dataSource.OpenConnectionAsync(ct);
        await using var cmd = ImportSql.Command("""
            select kind, coalesce(file_name, ''), rows, applied_at, coalesce(summary, '{}')::text
            from inbox_batch where kind in ('excel_items', 'excel_tasks') and applied_at is not null
            order by received_at desc limit $1
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = limit });
        var list = new List<BatchInfo>();
        await using var rd = await cmd.ExecuteReaderAsync(ct);
        while (await rd.ReadAsync(ct))
        {
            list.Add(new BatchInfo(rd.GetString(0) == "excel_items" ? ImportKind.Items : ImportKind.Tasks, rd.GetString(1), rd.GetInt32(2),
                new DateTimeOffset(rd.GetDateTime(3), TimeSpan.Zero),
                JsonSerializer.Deserialize<Dictionary<string, int>>(rd.GetString(4)) ?? new()));
        }
        return list;
    }
}

internal static class ImportReportExtensions
{
    /// <summary>Применять, если в файле есть хоть одна строка без ошибок.</summary>
    public static bool CanCommitAfterApply(this ImportReport r) => r.FileError == null && r.Rows > r.ErrorRows;
}
