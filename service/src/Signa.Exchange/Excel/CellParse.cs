using System.Globalization;

namespace Signa.Exchange.Excel;

/// <summary>Разбор значений ячеек так, как их пишут люди: «12,5» и «12.5», «1 200», «21.12.2026», «да» / «ha» / «yes».</summary>
public static class CellParse
{
    public static bool TryDecimal(string? s, out decimal value)
    {
        value = 0;
        if (string.IsNullOrWhiteSpace(s)) return false;
        var t = s.Trim().Replace(" ", "").Replace(" ", "").Replace(',', '.');
        return decimal.TryParse(t, NumberStyles.AllowDecimalPoint | NumberStyles.AllowLeadingSign | NumberStyles.AllowExponent,
                   CultureInfo.InvariantCulture, out value)
               && decimal.Round(value, 3) == value && Math.Abs(value) < 1_000_000_000_000m;
    }

    private static readonly string[] DateFormats =
    [
        "dd.MM.yyyy", "d.M.yyyy", "dd.MM.yy", "d.M.yy", "yyyy-MM-dd", "yyyy-MM-dd HH:mm:ss", "dd/MM/yyyy", "d/M/yyyy",
        "dd.MM.yyyy H:mm", "dd.MM.yyyy H:mm:ss",
    ];

    public static bool TryDate(string? s, out DateOnly value)
    {
        value = default;
        if (string.IsNullOrWhiteSpace(s)) return false;
        var t = s.Trim();
        if (DateTime.TryParseExact(t, DateFormats, CultureInfo.InvariantCulture, DateTimeStyles.None, out var dt))
        {
            value = DateOnly.FromDateTime(dt);
            return true;
        }
        // Дата, сохранённая числом (серийный номер Excel), если формат ячейки потерян.
        if (double.TryParse(t, NumberStyles.Float, CultureInfo.InvariantCulture, out var serial) && serial is > 20000 and < 80000)
        {
            value = DateOnly.FromDateTime(DateTime.FromOADate(serial));
            return true;
        }
        return false;
    }

    private static readonly HashSet<string> Yes = new(StringComparer.Ordinal) { "да", "д", "yes", "y", "ha", "1", "true", "+", "истина", "x", "х" };
    private static readonly HashSet<string> No = new(StringComparer.Ordinal) { "нет", "н", "no", "n", "yoq", "0", "false", "-", "ложь" };

    /// <summary>null — пусто; false/true; иначе — ошибка (ok = false).</summary>
    public static bool TryYesNo(string? s, out bool? value)
    {
        value = null;
        if (string.IsNullOrWhiteSpace(s)) return true;
        var t = FileLayout.Normalize(s);
        if (t.Length == 0) t = s.Trim();
        if (Yes.Contains(t)) { value = true; return true; }
        if (No.Contains(t)) { value = false; return true; }
        if (t == FileLayout.Normalize(ExchangeText.Get("yes", "uz")) || t == FileLayout.Normalize(ExchangeText.Get("yes", "en"))) { value = true; return true; }
        if (t == FileLayout.Normalize(ExchangeText.Get("no", "uz")) || t == FileLayout.Normalize(ExchangeText.Get("no", "en"))) { value = false; return true; }
        return false;
    }

    public static readonly string[] Kinds = ["inventory", "shipment", "receipt"];

    private static readonly Dictionary<string, string> KindNames = BuildKinds();

    private static Dictionary<string, string> BuildKinds()
    {
        var d = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var k in Kinds)
        {
            d[k] = k;
            foreach (var n in ExchangeText.AllLanguages("kind." + k)) d[FileLayout.Normalize(n)] = k;
        }
        d[FileLayout.Normalize("инв")] = "inventory";
        d[FileLayout.Normalize("пересчёт")] = "inventory";
        d[FileLayout.Normalize("приход")] = "receipt";
        d[FileLayout.Normalize("расход")] = "shipment";
        return d;
    }

    public static string? Kind(string? s) => s == null ? null : KindNames.GetValueOrDefault(FileLayout.Normalize(s));

    /// <summary>Названия базовой единицы, штучной или мерной: такая «упаковка» с коэффициентом 1 — единица товара, отдельной упаковки нет.</summary>
    private static readonly HashSet<string> BaseUnits = new(StringComparer.Ordinal)
        { "шт", "штука", "штук", "ед", "dona", "pcs", "pc", "piece", "unit",
          "кг", "килограмм", "kg", "kilogramm", "г", "гр", "грамм", "g", "gr", "gramm", "т", "тонна", "tonna",
          "м", "метр", "m", "metr", "пм", "погм", "м2", "м3", "m2", "m3", "л", "литр", "l", "litr" };

    public static bool IsBaseUnit(string? s) => s != null && BaseUnits.Contains(FileLayout.Normalize(s));
}
