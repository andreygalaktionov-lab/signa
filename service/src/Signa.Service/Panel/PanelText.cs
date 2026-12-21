using System.Globalization;
using System.Resources;

namespace Signa.Service.Panel;

/// <summary>Словарь панели: Resources/Panel*.resx. Нет ключа в языке — откат на ru (ADR-0003).</summary>
public static class PanelText
{
    public static readonly string[] Languages = ["ru", "uz", "en"];
    public const string Fallback = "ru";

    internal static readonly ResourceManager Resources =
        new("Signa.Service.Resources.Panel", typeof(PanelText).Assembly);

    private static readonly Dictionary<string, CultureInfo> Cultures =
        Languages.ToDictionary(l => l, CultureInfo.GetCultureInfo);

    public static bool IsSupported(string? lang) => lang != null && Cultures.ContainsKey(lang);

    public static string Get(string key, string lang) =>
        Resources.GetString(key, Cultures.GetValueOrDefault(lang, Cultures[Fallback]))
        ?? Resources.GetString(key, Cultures[Fallback])
        ?? key;

    public static string Format(string key, string lang, params object[] args) =>
        string.Format(Cultures.GetValueOrDefault(lang, Cultures[Fallback]), Get(key, lang), args);
}
