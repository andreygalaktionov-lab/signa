using Signa.Exchange.Codes;

namespace Signa.Exchange.Excel;

/// <summary>
/// Файл товаров без понятных заголовков: колонки узнаются по содержимому первых строк. Штрихкод — колонка, где большинство
/// значений проходит фильтр кодов (верная контрольная цифра весит больше, иначе победил бы внутренний код); наименование —
/// колонка, где больше всего букв; единица — колонка из одних «шт», «кг», «м»… Остальное не угадываем: лучше не загрузить
/// колонку, чем принять цену за количество в коробе. Что распозналось, человек видит на странице проверки.
/// </summary>
internal static class ColumnGuess
{
    public const int SampleRows = 200;
    private const int MinBarcodeLength = 6; // короче — номер строки, цена, остаток

    /// <summary>null — не похоже на список товаров. HeaderRows — сколько первых строк образца занимает незнакомый заголовок.</summary>
    public static (Dictionary<string, int> Map, int HeaderRows)? Items(IReadOnlyList<string?[]> rows)
    {
        var width = rows.Count == 0 ? 0 : rows.Max(r => r.Length);
        int barcode = -1, name = -1, unit = -1;
        double bestCode = 0, bestLetters = 0;
        for (var c = 0; c < width; c++)
        {
            var cells = rows.Select(r => c < r.Length ? r[c]?.Trim() : null).Where(v => !string.IsNullOrEmpty(v)).ToList();
            if (cells.Count == 0) continue;
            var good = cells.Count(v => IsBarcode(v!));
            if (good * 2 >= cells.Count)
            {
                var score = good + 2.0 * cells.Count(v => HasEanCheckDigit(v!));
                if (score > bestCode) (bestCode, barcode) = (score, c);
            }
        }
        if (barcode < 0) return null;
        for (var c = 0; c < width; c++)
        {
            if (c == barcode) continue;
            var cells = rows.Select(r => c < r.Length ? r[c]?.Trim() : null).Where(v => !string.IsNullOrEmpty(v)).ToList();
            if (cells.Count == 0) continue;
            var units = cells.Count(v => CellParse.IsBaseUnit(v));
            if (units > 0 && units * 10 >= cells.Count * 8)
            {
                if (unit < 0) unit = c;
                continue;
            }
            double letters = cells.Sum(v => v!.Count(char.IsLetter));
            if (letters > bestLetters) (bestLetters, name) = (letters, c);
        }
        if (name < 0) return null;

        var map = new Dictionary<string, int> { ["barcode"] = barcode, ["name"] = name };
        if (unit >= 0) map["package"] = unit;
        // Заголовок незнакомыми словами или название отчёта над таблицей: строки до первого штрихкода, где в его колонке нет цифр.
        var header = 0;
        while (header < rows.Count && !(Cell(rows[header], barcode) ?? "").Any(char.IsDigit)) header++;
        if (header == rows.Count) return null;
        // Товар без штрихкода в первых строках заголовком не считается, если заполнено наименование, а ячейка штрихкода пуста.
        for (var i = 0; i < header; i++)
            if (Cell(rows[i], barcode) == null && Cell(rows[i], name) != null && rows.Take(header).All(r => Cell(r, barcode) == null)) { header = i; break; }
        return (map, header);
    }

    private static string? Cell(string?[] r, int c) => c < r.Length && !string.IsNullOrWhiteSpace(r[c]) ? r[c]!.Trim() : null;

    private static bool IsBarcode(string v) => v.Length >= MinBarcodeLength && v.Any(char.IsDigit) && BarcodeValidator.Check(v).Ok;

    private static bool HasEanCheckDigit(string v)
    {
        if (v.Length is not (8 or 12 or 13 or 14) || !v.All(char.IsAsciiDigit)) return false;
        var sum = 0;
        for (var i = v.Length - 2; i >= 0; i--) sum += (v[i] - '0') * ((v.Length - 2 - i) % 2 == 0 ? 3 : 1);
        return (10 - sum % 10) % 10 == v[^1] - '0';
    }
}
