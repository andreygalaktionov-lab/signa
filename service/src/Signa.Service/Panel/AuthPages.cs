using System.Net;
using System.Text;
using Signa.Service.Security;

namespace Signa.Service.Panel;

/// <summary>
/// Вход в панель (ADR-0011). Пароль придумывают при первом открытии, и только на самом компьютере со службой: иначе
/// его мог бы задать любой в той же сети. Дальше — вход паролем с любого компьютера локальной сети.
/// </summary>
public static class AuthPages
{
    private const string LoginPath = "/login";
    private const string FirstPath = "/password";

    /// <summary>Без входа: оформление, скачивание приложения на ТСД (он пароля не знает), состояние службы и сам вход.</summary>
    private static bool IsOpen(PathString path) =>
        path == "/panel.css" || path.StartsWithSegments("/fonts") || path == "/health" || path == AppDownload.UrlPath
        || path == LoginPath || path == FirstPath;

    public static async Task Require(HttpContext http, Func<Task> next, int panelPort, PanelPassword password)
    {
        if (http.Connection.LocalPort != panelPort || IsOpen(http.Request.Path))
        {
            await next();
            return;
        }
        if (password.IsSet && password.IsValidToken(http.Request.Cookies[PanelPassword.Cookie]))
        {
            http.Response.Headers.CacheControl = "no-store"; // после выхода страницу не вернуть кнопкой «Назад»
            await next();
            return;
        }
        var target = HttpMethods.IsGet(http.Request.Method) ? http.Request.Path + http.Request.QueryString : "/";
        http.Response.Redirect((password.IsSet ? LoginPath : FirstPath) + "?next=" + Uri.EscapeDataString(target));
    }

    public static void Map(RouteGroupBuilder g)
    {
        g.MapGet(LoginPath, (HttpContext http, SignaOptions o, PanelPassword p) =>
            !p.IsSet ? Go(FirstPath + http.Request.QueryString) : Page(http, o, "login", LoginForm(http, o, p, http.Request.Query["next"], null)));

        g.MapPost(LoginPath, async (HttpContext http, SignaOptions o, PanelPassword p) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            if (!p.IsSet) return Go(FirstPath);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var from = http.Connection.RemoteIpAddress;
            if (!p.Verify(form["password"].ToString(), from))
                return Page(http, o, "login", LoginForm(http, o, p, form["next"], p.IsLocked(from) ? "auth.locked" : "auth.wrong"));
            SignIn(http, p);
            return Go(LocalPath(form["next"]));
        });

        g.MapGet(FirstPath, (HttpContext http, SignaOptions o, PanelPassword p) =>
            p.IsSet ? Go(LoginPath + http.Request.QueryString) : Page(http, o, "password", FirstForm(http, o, http.Request.Query["next"], null)));

        g.MapPost(FirstPath, async (HttpContext http, SignaOptions o, PanelPassword p) =>
        {
            if (!ExchangePages.SameOrigin(http) || !FromThisComputer(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var pw = form["password"].ToString();
            if (!PanelPassword.IsAcceptable(pw)) return Page(http, o, "password", FirstForm(http, o, form["next"], "auth.short"));
            if (!p.TrySetFirst(pw)) return Go(LoginPath);
            SignIn(http, p);
            return Go(LocalPath(form["next"]));
        });

        g.MapPost("/logout", (HttpContext http) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            http.Response.Cookies.Delete(PanelPassword.Cookie, new CookieOptions { Path = "/" });
            return Go(LoginPath);
        });

        g.MapPost("/settings/password", async (HttpContext http, SignaOptions o, PanelPassword p) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var lang = PanelEndpoints.ResolveLanguage(http, o);
            var from = http.Connection.RemoteIpAddress;
            var error = !PanelPassword.IsAcceptable(form["new"]) ? "auth.short"
                : p.Verify(form["old"].ToString(), from) ? null
                : p.IsLocked(from) ? "auth.locked" : "auth.wrong";
            if (error == null)
            {
                p.Set(form["new"].ToString());
                SignIn(http, p);
            }
            var text = PanelText.Format(error ?? "auth.changed", lang, PanelPassword.MinLength);
            var body = (error == null ? $"<p class=\"note good\">{E(text)}</p>" : ExchangePages.Notice(text, true))
                       + $"<p><a href=\"/settings\">{E(PanelText.Get("nav.settings", lang))}</a></p>";
            return Html(PanelEndpoints.Layout(lang, "settings", "/settings", body));
        });
    }

    /// <summary>Карточка в «Настройках»: сменить пароль, выйти.</summary>
    internal static string SettingsCard(string lang)
    {
        string T(string k) => E(PanelText.Format(k, lang, PanelPassword.MinLength));
        return $"""
            <section class="card"><h2>{T("auth.card")}</h2><p class="desc">{T("auth.card.hint")}</p>
            <form method="post" action="/settings/password">
            <label class="field">{T("auth.old")}<input type="password" name="old" required autocomplete="current-password"></label>
            <label class="field">{T("auth.new")}<input type="password" name="new" required minlength="{PanelPassword.MinLength}" maxlength="{PanelPassword.MaxLength}" autocomplete="new-password"></label>
            <p><button type="submit">{T("auth.change")}</button></p></form>
            <form method="post" action="/logout"><button type="submit" class="btn ghost">{T("auth.logout")}</button></form></section>
            """;
    }

    private static string LoginForm(HttpContext http, SignaOptions o, PanelPassword p, string? next, string? error)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        return Form(LoginPath, "auth.password", "current-password", "auth.login", next, error, lang)
               + $"<details class=\"small\"><summary>{E(PanelText.Get("auth.forgot", lang))}</summary><p>{E(PanelText.Get("auth.forgot.hint", lang))}<br><code>{E(p.FilePath)}</code></p></details>";
    }

    private static string FirstForm(HttpContext http, SignaOptions o, string? next, string? error)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        return FromThisComputer(http)
            ? Form(FirstPath, "auth.new", "new-password", "auth.save", next, error, lang)
            : ExchangePages.Notice(PanelText.Get("auth.first.remote", lang), true);
    }

    private static string Form(string action, string label, string autocomplete, string button, string? next, string? error, string lang)
    {
        string T(string k) => E(PanelText.Format(k, lang, PanelPassword.MinLength));
        var min = action == FirstPath ? $" minlength=\"{PanelPassword.MinLength}\"" : "";
        return (error == null ? "" : ExchangePages.Notice(PanelText.Format(error, lang, PanelPassword.MinLength), true)) + $"""
            <form method="post" action="{action}"><input type="hidden" name="next" value="{E(LocalPath(next))}">
            <label class="field">{T(label)}<input type="password" name="password" required autofocus{min} maxlength="{PanelPassword.MaxLength}" autocomplete="{autocomplete}"></label>
            <p><button type="submit">{T(button)}</button></p></form>
            """;
    }

    private static void SignIn(HttpContext http, PanelPassword p) =>
        // Secure не ставим: панель — HTTP в локальной сети (ADR-0005 п. 4).
        http.Response.Cookies.Append(PanelPassword.Cookie, p.NewToken()!, new CookieOptions
        {
            HttpOnly = true, SameSite = SameSiteMode.Lax, MaxAge = PanelPassword.SessionLife, Path = "/",
        });

    /// <summary>Запрос с самого компьютера службы: через localhost или через его же сетевой адрес.</summary>
    internal static bool FromThisComputer(HttpContext http) =>
        http.Connection.RemoteIpAddress is { } r && (IPAddress.IsLoopback(r) || r.Equals(http.Connection.LocalIpAddress));

    /// <summary>Куда вернуться после входа — только страница этой панели.</summary>
    internal static string LocalPath(string? next) =>
        next is { Length: > 0 and < 2000 } && next[0] == '/' && !(next.Length > 1 && next[1] is '/' or '\\')
        && !next.Any(char.IsControl) && !next.StartsWith(LoginPath, StringComparison.Ordinal) && !next.StartsWith(FirstPath, StringComparison.Ordinal)
            ? next : "/";

    private static IResult Page(HttpContext http, SignaOptions o, string key, string body)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        return Html(PanelEndpoints.Layout(lang, key, PanelEndpoints.PathWithoutLang(http), body, menu: false));
    }

    private static IResult Go(string path) => Results.Redirect(path, permanent: false, preserveMethod: false);

    private static IResult Html(string html) => Results.Text(html, "text/html; charset=utf-8", Encoding.UTF8);

    private static string E(string? s) => WebUtility.HtmlEncode(s ?? "");
}
