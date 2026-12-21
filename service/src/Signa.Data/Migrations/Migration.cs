using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace Signa.Data.Migrations;

/// <summary>Одна миграция: номер, имя и SQL. Контрольная сумма не зависит от переводов строк (git на Windows).</summary>
public sealed record Migration(int Version, string Name, string Sql)
{
    // Вычисляемое свойство, а не поле: `with { Sql = ... }` не должен унести старую сумму.
    public string Checksum => Convert.ToHexStringLower(
        SHA256.HashData(Encoding.UTF8.GetBytes(Sql.Replace("\r\n", "\n"))));
}

public interface IMigrationSource
{
    IReadOnlyList<Migration> Load();
}

/// <summary>Миграции из встроенных ресурсов сборки: Migrations/Sql/NNNN_имя.sql.</summary>
public sealed partial class EmbeddedMigrationSource : IMigrationSource
{
    private const string Prefix = "Signa.Migrations.";

    [GeneratedRegex(@"^(\d{4})_([a-z0-9_]+)\.sql$")]
    private static partial Regex NamePattern();

    public IReadOnlyList<Migration> Load()
    {
        var asm = typeof(EmbeddedMigrationSource).Assembly;
        var list = new List<Migration>();
        foreach (var res in asm.GetManifestResourceNames().Where(n => n.StartsWith(Prefix, StringComparison.Ordinal)))
        {
            var file = res[Prefix.Length..];
            var m = NamePattern().Match(file);
            if (!m.Success) throw new InvalidOperationException($"Bad migration file name: {file}");
            list.Add(new Migration(int.Parse(m.Groups[1].Value), m.Groups[2].Value, Read(asm, res)));
        }
        return Validate(list);
    }

    public static IReadOnlyList<Migration> Validate(IEnumerable<Migration> migrations)
    {
        var sorted = migrations.OrderBy(m => m.Version).ToList();
        var dup = sorted.GroupBy(m => m.Version).FirstOrDefault(g => g.Count() > 1);
        if (dup != null) throw new InvalidOperationException($"Duplicate migration version {dup.Key}");
        if (sorted.Any(m => m.Version <= 0)) throw new InvalidOperationException("Migration versions start at 1");
        return sorted;
    }

    private static string Read(Assembly asm, string res)
    {
        using var s = asm.GetManifestResourceStream(res)!;
        using var r = new StreamReader(s, Encoding.UTF8);
        return r.ReadToEnd();
    }
}

/// <summary>Миграции, переданные списком (тесты).</summary>
public sealed class ListMigrationSource(params Migration[] migrations) : IMigrationSource
{
    public IReadOnlyList<Migration> Load() => EmbeddedMigrationSource.Validate(migrations);
}
