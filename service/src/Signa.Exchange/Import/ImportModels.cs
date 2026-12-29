namespace Signa.Exchange.Import;

public enum ImportKind { Items, Tasks }

public static class ImportKinds
{
    /// <summary>Значение inbox_batch.kind.</summary>
    public static string BatchKind(this ImportKind k) => k == ImportKind.Items ? "excel_items" : "excel_tasks";

    public static string Slug(this ImportKind k) => k == ImportKind.Items ? "items" : "tasks";

    public static bool TryParse(string? s, out ImportKind kind)
    {
        kind = s == "tasks" ? ImportKind.Tasks : ImportKind.Items;
        return s is "items" or "tasks";
    }
}

/// <summary>Ошибка строки: номер строки файла, ключ словаря (Excel.resx) и подстановки.</summary>
public readonly record struct RowError(int Row, string Key, object?[] Args)
{
    public string Text(string lang) => ExchangeText.Format(Key, lang, Args.Select(a => a is LocalizedArg l ? ExchangeText.Get(l.Key, lang) : a).ToArray());
}

/// <summary>Подстановка, которая сама переводится (например, причина отказа фильтра кодов).</summary>
public sealed record LocalizedArg(string Key);

public sealed record ImportOptions
{
    /// <summary>Товары: пометить удалёнными товары из Excel, которых нет в файле (contracts/excel-v1.md §1 — только явно).</summary>
    public bool DeleteMissing { get; init; }
    /// <summary>Язык для созданных службой названий (склад по умолчанию).</summary>
    public string Lang { get; init; } = "ru";
}

/// <summary>Отчёт загрузки: и предпросмотр, и применение строятся одним и тем же кодом.</summary>
public sealed class ImportReport
{
    public const int MaxStoredErrors = 10_000;

    public required ImportKind Kind { get; init; }
    public required string Sha256 { get; init; }
    public string FileName { get; init; } = "";
    public int Rows { get; set; }
    public int ErrorRows => _errorRows.Count;
    public int TotalErrors { get; private set; }
    public List<RowError> Errors { get; } = new();
    public int Warnings { get; set; }
    public SortedDictionary<string, int> Counts { get; } = new(StringComparer.Ordinal);
    public RowError? FileError { get; set; }
    /// <summary>В файле не было понятных заголовков: колонки узнаны по содержимому, человек должен свериться с образцом.</summary>
    public bool Guessed { get; set; }
    /// <summary>Первые строки файла так, как их поняла служба: ключ колонки → значение.</summary>
    public const int SampleSize = 5;
    public List<string> SampleColumns { get; } = new();
    public List<string?[]> Sample { get; } = new();
    public bool AlreadyLoaded { get; set; }
    public DateTimeOffset? LoadedAt { get; set; }
    public bool Committed { get; set; }
    public double ReadMs { get; set; }
    public double ApplyMs { get; set; }

    private readonly HashSet<int> _errorRows = new();

    public void Error(int row, string key, params object?[] args)
    {
        _errorRows.Add(row);
        TotalErrors++;
        if (Errors.Count < MaxStoredErrors) Errors.Add(new RowError(row, key, args));
    }

    public void Count(string key, int n) => Counts[key] = Counts.GetValueOrDefault(key) + n;

    public bool CanCommit => FileError == null && !AlreadyLoaded && !Committed && Rows > ErrorRows;
}
