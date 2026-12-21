using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using Signa.Service.Api;

namespace Signa.Service.Panel;

/// <summary>Сведения о приложении ТСД из app\version.json (пишет сборка установщика, tools/installer).</summary>
public sealed record AppPackage(
    [property: JsonPropertyName("versionName")] string? VersionName,
    [property: JsonPropertyName("versionCode")] long VersionCode,
    [property: JsonPropertyName("sha256")] string? Sha256,
    [property: JsonPropertyName("size")] long Size);

/// <summary>
/// Раздача APK приложения ТСД с порта панели (docs/spec/web-panel.md, «Скачать приложение»): установщик кладёт
/// <c>app\signa-tsd.apk</c> и <c>app\version.json</c> рядом со службой. ТСД сканирует QR и скачивает APK по локальной сети,
/// интернет не нужен. Порт панели — только локальная сеть (NetworkFilter), APK не содержит секретов.
/// </summary>
public static class AppDownload
{
    public const string FileName = "signa-tsd.apk";
    public const string UrlPath = "/app/" + FileName;

    /// <summary>Папка с APK; в тестах подменяется.</summary>
    internal static string Directory { get; set; } = Path.Combine(AppContext.BaseDirectory, "app");

    private static string ApkPath => Path.Combine(Directory, FileName);

    public static void Map(RouteGroupBuilder g)
    {
        g.MapGet(UrlPath, () => File.Exists(ApkPath)
            ? Results.File(ApkPath, "application/vnd.android.package-archive", FileName, enableRangeProcessing: true)
            : Results.NotFound());
    }

    /// <summary>APK и его версия; null — APK в папке службы нет.</summary>
    public static AppPackage? Find()
    {
        if (!File.Exists(ApkPath)) return null;
        try
        {
            var meta = Path.Combine(Directory, "version.json");
            if (File.Exists(meta) && JsonSerializer.Deserialize<AppPackage>(File.ReadAllBytes(meta)) is { } p) return p;
        }
        catch (JsonException)
        {
        }
        return new AppPackage(null, 0, null, new FileInfo(ApkPath).Length);
    }

    /// <summary>Адрес скачивания для QR: сетевой адрес компьютера, даже если панель открыта через localhost.</summary>
    public static string Url(string? panelHost, int panelPort)
    {
        var host = Pairing.LanHosts(panelHost).FirstOrDefault() ?? "localhost";
        return $"http://{host}:{panelPort}{UrlPath}";
    }

    /// <summary>Блок «Приложение для ТСД» на странице «Устройства».</summary>
    public static string Render(string? panelHost, int panelPort, string lang)
    {
        static string E(string? s) => WebUtility.HtmlEncode(s ?? "");
        string T(string k) => E(PanelText.Get(k, lang));
        var sb = new StringBuilder();
        sb.Append("<section class=\"card\"><h2>").Append(T("dev.app.title")).Append("</h2>");
        if (Find() is not { } p)
            return sb.Append(ExchangePages.Notice(PanelText.Get("dev.app.missing", lang), true)).Append("</section>").ToString();
        var url = Url(panelHost, panelPort);
        sb.Append("<p class=\"desc\">").Append(T("dev.app.hint")).Append("</p><div class=\"qr\">").Append(DevicesPages.QrSvg(url))
          .Append("</div><p><a class=\"btn ghost\" href=\"").Append(E(UrlPath)).Append("\">").Append(T("dev.app.download")).Append("</a> ")
          .Append("<code>").Append(E(url)).Append("</code></p><p class=\"small\">")
          .Append(E(PanelText.Format("dev.app.version", lang, p.VersionName ?? "?", Math.Round(p.Size / 1048576.0, 1))));
        if (!string.IsNullOrEmpty(p.Sha256)) sb.Append("<br>SHA-256: <code class=\"fp\">").Append(E(p.Sha256)).Append("</code>");
        return sb.Append("</p></section>").ToString();
    }
}
