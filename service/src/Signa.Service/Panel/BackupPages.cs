using System.Net;
using System.Text;
using Microsoft.AspNetCore.Http.Features;
using Signa.Service.Hosting;

namespace Signa.Service.Panel;

/// <summary>«Резервные копии»: список, «Сделать сейчас», скачать, вторая папка, восстановить (ADR-0011).</summary>
public static class BackupPages
{
    private const long MaxUpload = 20L * 1024 * 1024 * 1024;

    public static void Map(RouteGroupBuilder g)
    {
        g.MapGet("/backups", (HttpContext http, SignaOptions o, Backups b) =>
            Page(http, o, b, http.Request.Query["ok"].ToString() is "made" or "saved" or "uploaded" or "restored" ? "bak.ok." + http.Request.Query["ok"] : null, null));

        g.MapGet("/backups/file", (Backups b, string? name) =>
            b.Find(name) is { } path ? Results.File(path, "application/octet-stream", name) : Results.NotFound());

        g.MapPost("/backups/create", (HttpContext http, SignaOptions o, Backups b) => Do(http, o, b, "made", () => b.CreateAsync(CancellationToken.None)));

        g.MapPost("/backups/second", async (HttpContext http, SignaOptions o, Backups b) =>
        {
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            return await Do(http, o, b, "saved", () =>
            {
                b.SetSecondDir(form["dir"]);
                return Task.CompletedTask;
            });
        });

        g.MapPost("/backups/upload", async (HttpContext http, SignaOptions o, Backups b) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            if (http.Features.Get<IHttpMaxRequestBodySizeFeature>() is { IsReadOnly: false } limit) limit.MaxRequestBodySize = MaxUpload;
            var form = await http.Request.ReadFormAsync(new FormOptions { MultipartBodyLengthLimit = MaxUpload }, http.RequestAborted);
            return await Do(http, o, b, "uploaded", async () =>
            {
                if (form.Files["file"] is not { Length: > 0 } file) throw new BackupException("xl.no_file");
                await using var s = file.OpenReadStream();
                await b.UploadAsync(s, http.RequestAborted);
            });
        });

        g.MapPost("/backups/restore", async (HttpContext http, SignaOptions o, Backups b) =>
        {
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            // Закрытая вкладка браузера восстановление не прерывает.
            return await Do(http, o, b, "restored", () =>
                form["sure"] == "1" ? b.RestoreAsync(form["name"].ToString()) : throw new BackupException("bak.sure.need"));
        });
    }

    private static async Task<IResult> Do(HttpContext http, SignaOptions o, Backups b, string ok, Func<Task> action)
    {
        if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
        try
        {
            await action();
            return Results.Redirect("/backups?ok=" + ok, permanent: false, preserveMethod: false);
        }
        catch (BackupException e)
        {
            return Page(http, o, b, e.Key, e.Message == e.Key ? "" : e.Message);
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            http.RequestServices.GetRequiredService<ILoggerFactory>().CreateLogger(typeof(BackupPages)).LogError(e, "Backup action failed");
            return Page(http, o, b, "bak.failed", e.Message);
        }
    }

    /// <summary>Строка на главной: когда была последняя копия; красная — если копии нет или ей больше двух суток.</summary>
    internal static string HomeRow(Backups b, string lang)
    {
        var last = b.Last;
        var ok = b.LastError == null && last != null && (DateTime.UtcNow - last.CreatedUtc).Duration() < Backups.Every * 2;
        var text = last == null ? PanelText.Get("bak.none", lang) : PanelText.Format("bak.last", lang, Time(last.CreatedUtc));
        return $"<tr><th>{E(PanelText.Get("nav.backups", lang))}</th><td><span class=\"dot {(ok ? "ok" : last == null && b.LastError == null ? "wait" : "bad")}\"></span>{E(text)}</td><td>"
               + (b.SecondError != null ? E(PanelText.Get("bak.second.failed", lang)) + " " : "")
               + $"<a href=\"/backups\">{E(PanelText.Get("bak.open", lang))}</a></td></tr>";
    }

    private static IResult Page(HttpContext http, SignaOptions o, Backups b, string? key, string? error)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        string T(string k, params object[] a) => E(PanelText.Format(k, lang, a));
        var sb = new StringBuilder();
        if (key != null && error == null) sb.Append($"<p class=\"note good\">{T(key)}</p>");
        else if (key != null) sb.Append(ExchangePages.Notice(PanelText.Get(key, lang), true)).Append(error!.Length > 0 ? $"<details class=\"small\"><summary>{T("bak.details")}</summary><pre>{E(error)}</pre></details>" : "");
        if (b.LastError is { } le) sb.Append(ExchangePages.Notice(PanelText.Get("bak.last_failed", lang), true)).Append($"<pre>{E(le)}</pre>");
        if (b.SecondError is { } se) sb.Append(ExchangePages.Notice(PanelText.Get("bak.second.failed", lang), true)).Append($"<pre>{E(se)}</pre>");

        sb.Append($"<form method=\"post\" action=\"/backups/create\"><button type=\"submit\">{T("bak.make")}</button></form>");
        sb.Append($"""
            <h2>{T("bak.second.title")}</h2><p class="desc">{T("bak.second.hint")}</p>
            <form method="post" action="/backups/second"><label class="field">{T("bak.second.label")}<input name="dir" size="50" maxlength="240" placeholder="D:\Signa" value="{E(b.SecondDir)}"></label>
            <p><button type="submit">{T("bak.second.save")}</button></p></form>
            """);

        var files = b.List();
        sb.Append($"<h2>{T("bak.list")}</h2>");
        if (files.Count == 0) sb.Append($"<p>{T("bak.none")}</p>");
        else
        {
            sb.Append($"<table class=\"grid\"><tr><th>{T("bak.when")}</th><th>{T("bak.kind")}</th><th class=\"num\">{T("bak.size")}</th><th></th></tr>");
            foreach (var f in files)
            {
                var kind = f.Name.StartsWith("before-restore-", StringComparison.Ordinal) ? "bak.kind.restore"
                    : f.Name.StartsWith("uploaded-", StringComparison.Ordinal) ? "bak.kind.uploaded"
                    : f.Name.StartsWith("pre-migrate-", StringComparison.Ordinal) ? "bak.kind.update" : "bak.kind.daily";
                sb.Append($"<tr><td>{E(Time(f.CreatedUtc))}</td><td>{T(kind)}</td><td class=\"num\">{T("bak.mb", Math.Max(0.1, Math.Round(f.Size / 1048576.0, 1)))}</td><td><a href=\"/backups/file?name={Uri.EscapeDataString(f.Name)}\">{T("bak.download")}</a></td></tr>");
            }
            sb.Append("</table>");
        }

        sb.Append($"""
            <details class="step"><summary>{T("bak.restore.title")}</summary><p>{T("bak.restore.hint")}</p>
            <form method="post" action="/backups/upload" enctype="multipart/form-data"><label class="field">{T("bak.upload.label")}<input type="file" name="file" required accept=".dump"></label>
            <p><button type="submit" class="btn ghost">{T("bak.upload")}</button></p></form>
            """);
        if (files.Count > 0)
        {
            sb.Append($"<form method=\"post\" action=\"/backups/restore\"><label class=\"field\">{T("bak.restore.choose")}<select name=\"name\">");
            foreach (var f in files) sb.Append($"<option value=\"{E(f.Name)}\">{E(Time(f.CreatedUtc))} — {E(f.Name)}</option>");
            sb.Append($"</select></label><label class=\"check\"><input type=\"checkbox\" name=\"sure\" value=\"1\" required> {T("bak.restore.sure")}</label><p><button type=\"submit\">{T("bak.restore")}</button></p></form>");
        }
        sb.Append($"</details><p class=\"small\">{T("bak.folder")} <code>{E(b.Dir)}</code></p>");
        return Results.Text(PanelEndpoints.Layout(lang, "backups", "/backups", sb.ToString()), "text/html; charset=utf-8", Encoding.UTF8);
    }

    private static string Time(DateTime utc) => PanelTime.Format(utc);

    private static string E(string? s) => WebUtility.HtmlEncode(s ?? "");
}
