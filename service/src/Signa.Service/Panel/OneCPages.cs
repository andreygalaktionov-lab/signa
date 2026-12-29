using System.Net;
using System.Text;
using Npgsql;
using Signa.Service.Api;
using Signa.Service.Hosting;

namespace Signa.Service.Panel;

/// <summary>«Подключение 1С» в «Настройках»: ключ, адрес, последний обмен (contracts/onec-api-v1.md).</summary>
public static class OneCPages
{
    public static void Map(RouteGroupBuilder g) =>
        g.MapPost("/settings/onec/key", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            return await ExchangePages.PageAsync(http, o, "settings", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                string T(string k) => E(PanelText.Get(k, lang));
                var key = await OneCApi.CreateKeyAsync(ds, http.RequestAborted);
                var hosts = string.Join("<br>", Pairing.ServiceHosts(http.Request.Host.Host, o.ApiPort).Select(h => $"<code>{E(h)}</code>"));
                return $"""
                    <section class="card"><h2>{T("onec.card")}</h2><p class="note good">{T("onec.key.ready")}</p>
                    <p>{T("onec.key")}<br><code class="fp">{E(key)}</code></p><p>{T("onec.address")}<br>{hosts}</p>
                    <p><a class="btn ghost" href="/settings">{T("onec.back")}</a></p></section>
                    """;
            });
        });

    internal static async Task<string> SettingsCardAsync(NpgsqlDataSource ds, string lang, CancellationToken ct)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var q = new NpgsqlCommand("""
            select l.last_seen, l.info->>'config', l.info->>'config_version', (select count(*) from outbox where target = '1c' and state = 'error'),
                   (select count(*) from outbox where target = '1c' and state = 'pending')
            from onec_link l where l.revoked_at is null
            """, c);
        var sb = new StringBuilder("<section class=\"card\"><h2>").Append(T("onec.card")).Append("</h2><p class=\"desc\">").Append(T("onec.hint")).Append("</p>");
        var connected = false;
        await using (var r = await q.ExecuteReaderAsync(ct))
            if (await r.ReadAsync(ct))
            {
                connected = true;
                sb.Append("<p>").Append(r.IsDBNull(0) ? T("onec.waiting") : E(PanelText.Format("onec.last", lang, PanelTime.Format(r.GetDateTime(0)))));
                if (!r.IsDBNull(1)) sb.Append("<br><span class=\"small\">").Append(E(r.GetString(1) + " " + (r.IsDBNull(2) ? "" : r.GetString(2)))).Append("</span>");
                sb.Append("</p>");
                if (r.GetInt64(4) > 0) sb.Append("<p>").Append(E(PanelText.Format("onec.pending", lang, r.GetInt64(4)))).Append("</p>");
                if (r.GetInt64(3) > 0) sb.Append("<p class=\"bad\">").Append(E(PanelText.Format("onec.errors", lang, r.GetInt64(3)))).Append("</p>");
            }
        if (connected) sb.Append("<p class=\"small\">").Append(T("onec.key.replace")).Append("</p>");
        return sb.Append("<form method=\"post\" action=\"/settings/onec/key\"><button type=\"submit\"").Append(connected ? " class=\"btn ghost\"" : "").Append('>')
            .Append(T(connected ? "onec.key.new" : "onec.key.create")).Append("</button></form></section>").ToString();
    }

    private static string E(string? s) => WebUtility.HtmlEncode(s ?? "");
}
