using System.Net;
using System.Text;
using Signa.Service.Health;
using Signa.Service.Security;

namespace Signa.Service.Panel;

/// <summary>
/// Оболочка веб-панели: страницы рендерятся на сервере простой строкой, без фреймворка — открываются мгновенно.
/// Разделы — по docs/spec/web-panel.md; в меню только то, что работает (заглушек нет).
/// </summary>
public static class PanelEndpoints
{
    public const string LangCookie = "signa_lang";

    /// <summary>Разделы панели в порядке меню: адрес и ключ словаря.</summary>
    public static readonly (string Slug, string Key)[] Sections =
    [
        ("", "home"), ("setup", "setup"), ("exchange", "exchange"), ("tasks", "tasks"), ("devices", "devices"),
        ("users", "users"), ("backups", "backups"), ("settings", "settings"),
    ];

    private static readonly Lazy<byte[]> Css = new(() =>
    {
        using var s = typeof(PanelEndpoints).Assembly.GetManifestResourceStream("Signa.Panel.panel.css")!;
        using var ms = new MemoryStream();
        s.CopyTo(ms);
        return ms.ToArray();
    });

    /// <summary>Шрифт Manrope (OFL, Panel/fonts): только латиница с узбекскими ʻ ʼ и кириллица, ~40 КБ.</summary>
    private static readonly Dictionary<string, byte[]> Fonts = new[] { "manrope-latin.woff2", "manrope-cyrillic.woff2" }
        .ToDictionary(n => n, n =>
        {
            using var s = typeof(PanelEndpoints).Assembly.GetManifestResourceStream("Signa.Panel.fonts." + n)!;
            using var ms = new MemoryStream();
            s.CopyTo(ms);
            return ms.ToArray();
        });

    /// <summary>Адрес текущей страницы с её параметрами, кроме lang: переключатель языка не теряет открытый файл.</summary>
    public static string PathWithoutLang(HttpContext http)
    {
        var rest = http.Request.Query.Where(kv => kv.Key != "lang")
            .SelectMany(kv => kv.Value.Select(v => Uri.EscapeDataString(kv.Key) + "=" + Uri.EscapeDataString(v ?? "")));
        var q = string.Join("&", rest);
        return http.Request.Path + (q.Length > 0 ? "?" + q : "");
    }

    public static void Map(IEndpointRouteBuilder routes, string panelHost)
    {
        var g = routes.MapGroup("").RequireHost(panelHost);
        g.MapGet("/panel.css", (HttpContext http) =>
        {
            http.Response.Headers.CacheControl = "public, max-age=3600";
            return Results.Bytes(Css.Value, "text/css; charset=utf-8");
        });
        g.MapGet("/fonts/{name}", (HttpContext http, string name) =>
        {
            if (!Fonts.TryGetValue(name, out var bytes)) return Results.NotFound();
            http.Response.Headers.CacheControl = "public, max-age=31536000, immutable";
            return Results.Bytes(bytes, "font/woff2");
        });
        ExchangePages.Map(g);
        DevicesPages.Map(g);
        UsersPages.Map(g);
        AppDownload.Map(g);
        SetupPage.Map(g);
        AuthPages.Map(g);
        BackupPages.Map(g);
        OneCPages.Map(g);
        g.MapGet("/", async (HttpContext http, HealthService health, Signa.Service.Hosting.Database db, SignaOptions options, Signa.Service.Hosting.Backups backups) =>
        {
            var lang = ResolveLanguage(http, options);
            var body = RenderHome(await health.CheckAsync(http.RequestAborted), lang, options, BackupPages.HomeRow(backups, lang));
            if (db.DataSource is { } ds && !(await SetupPage.LoadAsync(ds, http.RequestAborted)).Ready)
                body = $"<p class=\"note\">{E(PanelText.Get("setup.unfinished", lang))}</p><p><a class=\"btn\" href=\"/setup\">{E(PanelText.Get("nav.setup", lang))}</a></p>" + body;
            return Html(Layout(lang, "home", http.Request.Path, body));
        });
    }

    /// <summary>Язык: ?lang= (запоминается в cookie) → cookie → язык по умолчанию из установщика → ru.</summary>
    public static string ResolveLanguage(HttpContext http, SignaOptions options)
    {
        var q = http.Request.Query["lang"].ToString();
        if (PanelText.IsSupported(q))
        {
            http.Response.Cookies.Append(LangCookie, q, new CookieOptions
            {
                HttpOnly = true, SameSite = SameSiteMode.Lax, MaxAge = TimeSpan.FromDays(365), Path = "/",
            });
            return q;
        }
        var c = http.Request.Cookies[LangCookie];
        if (PanelText.IsSupported(c)) return c!;
        return PanelText.IsSupported(options.DefaultLanguage) ? options.DefaultLanguage : PanelText.Fallback;
    }

    /// <summary>Middleware: на порту панели — только локальная сеть.</summary>
    public static async Task LanOnly(HttpContext http, Func<Task> next, int panelPort, SignaOptions options)
    {
        if (http.Connection.LocalPort == panelPort && !NetworkFilter.IsLocalNetwork(http.Connection.RemoteIpAddress))
        {
            var lang = ResolveLanguage(http, options);
            http.Response.StatusCode = StatusCodes.Status403Forbidden;
            http.Response.ContentType = "text/html; charset=utf-8";
            await http.Response.WriteAsync(
                $"<!doctype html><html lang=\"{lang}\"><meta charset=\"utf-8\"><title>Signa</title>" +
                $"<h1>{E(PanelText.Get("forbidden.title", lang))}</h1><p>{E(PanelText.Get("forbidden.hint", lang))}</p></html>");
            return;
        }
        await next();
    }

    private static IResult Html(string html) => Results.Text(html, "text/html; charset=utf-8", Encoding.UTF8);

    private static string E(string s) => WebUtility.HtmlEncode(s);

    internal static string Layout(string lang, string active, string path, string body, bool menu = true)
    {
        var t = (string k) => E(PanelText.Get(k, lang));
        var sb = new StringBuilder(4096);
        sb.Append("<!doctype html><html lang=\"").Append(lang).Append("\"><head><meta charset=\"utf-8\">")
          .Append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
          .Append("<title>").Append(t("nav." + active)).Append(" — ").Append(t("app.title")).Append("</title>")
          .Append("<link rel=\"stylesheet\" href=\"/panel.css\"></head><body>")
          .Append("<header><a class=\"brand\" href=\"/\">").Append(t("app.title")).Append("</a>")
          .Append("<nav class=\"lang\" aria-label=\"").Append(t("lang.label")).Append("\">");
        foreach (var l in PanelText.Languages)
        {
            sb.Append("<a href=\"").Append(E(path)).Append(path.Contains('?') ? "&amp;lang=" : "?lang=").Append(l).Append('"')
              .Append(l == lang ? " aria-current=\"true\"" : "").Append(" hreflang=\"").Append(l).Append("\">")
              .Append(t("lang." + l)).Append("</a>");
        }
        sb.Append("</nav></header><div class=\"wrap\">").Append(menu ? "<nav class=\"menu\">" : "");
        foreach (var (slug, key) in menu ? Sections : [])
        {
            sb.Append("<a href=\"/").Append(slug).Append('"').Append(key == active ? " aria-current=\"page\"" : "")
              .Append('>').Append(t("nav." + key)).Append("</a>");
        }
        sb.Append(menu ? "</nav>" : "").Append("<main><h1>").Append(t("nav." + active)).Append("</h1><p class=\"desc\">")
          .Append(t("desc." + active)).Append("</p>").Append(body).Append("</main></div></body></html>");
        return sb.ToString();
    }

    private static string RenderHome(HealthReport h, string lang, SignaOptions options, string backupRow)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        string F(string k, params object[] a) => E(PanelText.Format(k, lang, a));
        var dbClass = h.Db.State switch { "ready" => "ok", "starting" => "wait", _ => "bad" };
        var dbState = h.Db.State switch { "ready" => T("state.ok"), "starting" => T("state.starting"), _ => T("state.failed") };

        var sb = new StringBuilder();
        sb.Append("<h2>").Append(T("home.question")).Append("</h2><table class=\"status\">");
        sb.Append("<tr><th>").Append(T("status.service")).Append("</th><td><span class=\"dot ok\"></span>")
          .Append(T("state.ok")).Append("</td><td>").Append(F("status.version", h.Version)).Append("</td></tr>");

        sb.Append("<tr><th>").Append(T("status.database")).Append("</th><td><span class=\"dot ").Append(dbClass).Append("\"></span>")
          .Append(dbState).Append("</td><td>");
        if (h.Db.SchemaVersion is { } v) sb.Append(F("db.schema", v, h.Db.ExpectedSchemaVersion));
        if (h.Db.State == "starting") sb.Append(T("db.starting.hint"));
        else if (h.Db.State != "ready")
        {
            sb.Append(F("db.failed.hint", options.LogDir));
            if (h.Db.Error != null) sb.Append("<pre>").Append(E(h.Db.Error)).Append("</pre>");
        }
        sb.Append("</td></tr>");

        sb.Append("<tr><th>").Append(T("status.disk")).Append("</th><td><span class=\"dot ").Append(h.Disk.Ok ? "ok" : "bad")
          .Append("\"></span>").Append(F("unit.gb", Math.Round(h.Disk.FreeBytes / 1073741824.0, 1))).Append("</td><td>")
          .Append(h.Disk.Ok ? "" : T("disk.low")).Append("</td></tr>");

        sb.Append(backupRow);
        sb.Append("<tr><th>").Append(T("status.cert")).Append("</th><td colspan=\"2\"><code class=\"fp\">")
          .Append(E(CertificateStore.Pretty(h.Tls.CertSha256))).Append("</code><br><small>")
          .Append(T("status.cert.hint")).Append("</small></td></tr></table>");
        return sb.ToString();
    }
}
