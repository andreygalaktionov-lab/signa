using System.Diagnostics;
using System.Text;
using Npgsql;
using SpreadCheetah;
using SpreadCheetah.Worksheets;
using Sylvan.Data.Excel;

namespace Signa.Tests.Infrastructure;

/// <summary>Тестовые файлы Excel: запись строками (как сделал бы пользователь) и чтение листов выгрузки.</summary>
public static class Xlsx
{
    public static async Task<string> WriteAsync(string dir, string name, IEnumerable<string?[]> rows, int hiddenRow = 0)
    {
        var path = Path.Combine(dir, name);
        await using var f = File.Create(path);
        await using var s = await Spreadsheet.CreateNewAsync(f);
        await s.StartWorksheetAsync("Лист1");
        var n = 0;
        foreach (var r in rows)
        {
            n++;
            var cells = r.Select(v => new Cell(v)).ToArray();
            if (n == hiddenRow) await s.AddRowAsync(cells, new RowOptions { Hidden = true });
            else await s.AddRowAsync(cells);
        }
        await s.FinishAsync();
        return path;
    }

    public static string WriteCsv(string dir, string name, IEnumerable<string?[]> rows, Encoding encoding)
    {
        var path = Path.Combine(dir, name);
        File.WriteAllLines(path, rows.Select(r => string.Join(';', r.Select(v => v ?? ""))), encoding);
        return path;
    }

    /// <summary>Все листы файла: имя → строки (значения как текст).</summary>
    public static Dictionary<string, List<string?[]>> Read(byte[] xlsx)
    {
        var tmp = Path.Combine(Path.GetTempPath(), $"signa-read-{Guid.NewGuid():N}.xlsx");
        File.WriteAllBytes(tmp, xlsx);
        try
        {
            var result = new Dictionary<string, List<string?[]>>();
            using var r = ExcelDataReader.Create(tmp, new ExcelDataReaderOptions { Schema = ExcelSchema.NoHeaders });
            do
            {
                var rows = new List<string?[]>();
                while (r.Read())
                {
                    var row = new string?[r.RowFieldCount];
                    for (var i = 0; i < row.Length; i++) row[i] = r.IsDBNull(i) ? null : r.GetString(i);
                    rows.Add(row);
                }
                result[r.WorksheetName!] = rows;
            } while (r.NextResult());
            return result;
        }
        finally
        {
            File.Delete(tmp);
        }
    }
}

/// <summary>Счётчик SQL-команд одной базы через ActivitySource Npgsql: «число запросов не зависит от объёма» (CLAUDE.md).</summary>
public sealed class SqlCounter : IDisposable
{
    private readonly ActivityListener _listener;
    private int _count;

    public SqlCounter(string database)
    {
        _listener = new ActivityListener
        {
            ShouldListenTo = s => s.Name == "Npgsql",
            Sample = (ref ActivityCreationOptions<ActivityContext> _) => ActivitySamplingResult.AllData,
            // Имя тега с базой менялось между версиями Npgsql (db.name / db.namespace) — ищем по значению.
            ActivityStopped = a =>
            {
                if (a.TagObjects.Any(t => t.Value is string v && v == database)) Interlocked.Increment(ref _count);
            },
        };
        ActivitySource.AddActivityListener(_listener);
    }

    public int Count => _count;

    public static string DatabaseOf(NpgsqlDataSource ds) => new NpgsqlConnectionStringBuilder(ds.ConnectionString).Database!;

    public void Dispose() => _listener.Dispose();
}
