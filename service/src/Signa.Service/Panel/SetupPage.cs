using System.Net;
using System.Text;
using Npgsql;
using Signa.Service.Hosting;

namespace Signa.Service.Panel;

/// <summary>
/// «Первые шаги»: путь от установки до первого скана на одной странице — товары, кладовщик, приложение, подключение ТСД,
/// работа. Состояние шагов берётся из базы, отдельно ничего не хранится; раскрыт первый невыполненный шаг.
/// Установщик открывает панель на этой странице.
/// </summary>
public static class SetupPage
{
    public sealed record Progress(long Items, long Users, long Devices, bool HasScans)
    {
        /// <summary>Можно работать: есть кто и на чём. Товары не обязательны — собирать штрихкоды можно и без справочника.</summary>
        public bool Ready => Users > 0 && Devices > 0;
    }

    public static async Task<Progress> LoadAsync(NpgsqlDataSource ds, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            select (select count(*) from item where not deleted),
                   (select count(*) from app_user where active and not deleted and pin_hash is not null),
                   (select count(*) from device where state = 'active'),
                   exists (select 1 from scan_event)
            """, c);
        await using var r = await cmd.ExecuteReaderAsync(ct);
        await r.ReadAsync(ct);
        return new Progress(r.GetInt64(0), r.GetInt64(1), r.GetInt64(2), r.GetBoolean(3));
    }

    public static void Map(RouteGroupBuilder g) =>
        g.MapGet("/setup", (HttpContext http, Database db, SignaOptions o) =>
            ExchangePages.PageAsync(http, o, "setup", db, async ds =>
                Render(await LoadAsync(ds, http.RequestAborted), http.Request.Host.Host, o.PanelPort, PanelEndpoints.ResolveLanguage(http, o))));

    private static string E(string? s) => WebUtility.HtmlEncode(s ?? "");

    internal static string Render(Progress p, string? panelHost, int panelPort, string lang)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        string Done(long n) => E(PanelText.Format("setup.done", lang, n));

        var app = AppDownload.Find() == null
            ? ExchangePages.Notice(PanelText.Get("dev.app.missing", lang), true)
            : $"<div class=\"qr\">{DevicesPages.QrSvg(AppDownload.Url(panelHost, panelPort))}</div><p class=\"small\"><code>{E(AppDownload.Url(panelHost, panelPort))}</code></p>";
        (string Key, bool Done, string Mark, string Body)[] steps =
        [
            ("items", p.Items > 0, Done(p.Items), $"""
                <form method="post" action="/exchange/upload" enctype="multipart/form-data"><input type="hidden" name="kind" value="items">
                <label class="field">{T("xl.file")}<input type="file" name="file" required accept=".xlsx,.xlsm,.xls,.xlsb,.csv"></label>
                <p><button type="submit">{T("xl.upload")}</button> <a class="btn ghost" href="/exchange/template/items?file_lang={lang}">{T("setup.items.template")}</a></p></form>
                """),
            ("user", p.Users > 0, Done(p.Users), $"""
                <form method="post" action="/users/save"><input type="hidden" name="next" value="setup"><input type="hidden" name="role" value="picker">
                <input type="hidden" name="lang" value="{lang}"><input type="hidden" name="active" value="1">
                <label class="field">{T("setup.user.name")}<input name="name" required maxlength="100"></label>
                <label class="field">{T("setup.user.pin")}<input name="pin" required inputmode="numeric" pattern="[0-9]{"{4,6}"}" maxlength="6" autocomplete="off"></label>
                <p><button type="submit">{T("setup.user.save")}</button></p></form>
                """),
            ("app", p.Devices > 0, T("setup.ok"), app),
            ("pair", p.Devices > 0, Done(p.Devices), $"<form method=\"post\" action=\"/devices/pair\"><p><button type=\"submit\">{T("setup.pair.button")}</button></p></form>"),
            ("work", p.HasScans, T("setup.ok"), $"<p><a class=\"btn ghost\" href=\"/exchange\">{T("setup.work.task")}</a> <a class=\"btn ghost\" href=\"/tasks\">{T("setup.work.result")}</a></p>"),
        ];
        var sb = new StringBuilder();
        var opened = false;
        for (var i = 0; i < steps.Length; i++)
        {
            var s = steps[i];
            // Товары можно пропустить: раз ТСД уже подключён, страница ведёт дальше.
            var open = !s.Done && !opened && !(s.Key == "items" && p.Ready);
            opened |= open;
            sb.Append("<details class=\"step").Append(s.Done ? " done" : "").Append('"').Append(open ? " open" : "").Append("><summary><span class=\"n\">")
              .Append(i + 1).Append("</span>").Append(T($"setup.{s.Key}.title"));
            if (s.Done) sb.Append(" <span class=\"mark\">").Append(s.Mark).Append("</span>");
            sb.Append("</summary><p>").Append(T($"setup.{s.Key}.hint")).Append("</p>").Append(s.Body).Append("</details>");
        }
        return sb.ToString();
    }
}
