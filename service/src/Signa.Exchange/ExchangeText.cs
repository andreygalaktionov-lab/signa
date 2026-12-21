using System.Globalization;
using System.Resources;

namespace Signa.Exchange;

/// <summary>Тексты файлов Excel и ошибок загрузки: Resources/Excel*.resx (ru — нейтральный, uz, en). Нет ключа — откат на ru.</summary>
public static class ExchangeText
{
    public static readonly string[] Languages = ["ru", "uz", "en"];
    public const string Fallback = "ru";

    internal static readonly ResourceManager Resources = new("Signa.Exchange.Resources.Excel", typeof(ExchangeText).Assembly);

    private static readonly Dictionary<string, CultureInfo> Cultures = Languages.ToDictionary(l => l, CultureInfo.GetCultureInfo);

    public static CultureInfo Culture(string lang) => Cultures.GetValueOrDefault(lang, Cultures[Fallback]);

    public static string Get(string key, string lang) =>
        Resources.GetString(key, Culture(lang)) ?? Resources.GetString(key, Cultures[Fallback]) ?? key;

    public static string Format(string key, string lang, params object?[] args) =>
        string.Format(Culture(lang), Get(key, lang), args);

    /// <summary>Значение во всех трёх языках — для распознавания заголовков и значений из файла.</summary>
    public static IEnumerable<string> AllLanguages(string key) => Languages.Select(l => Get(key, l)).Distinct();
}
