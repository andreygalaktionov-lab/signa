using System.Globalization;
using System.Net;
using System.Text;
using Npgsql;
using QRCoder;
using Signa.Data;
using Signa.Service.Api;
using Signa.Service.Hosting;
using Signa.Service.Security;

namespace Signa.Service.Panel;

/// <summary>
/// «Устройства» (docs/spec/web-panel.md): список ТСД, когда были на связи, версия приложения, отключение, QR подключения.
/// «Настройки»: пока одна — часовой пояс склада. Серверный рендер строкой, как вся панель.
/// </summary>
public static class DevicesPages
{
    /// <summary>ТСД «на связи», если запрос был не позже этого.</summary>
    private static readonly TimeSpan Online = TimeSpan.FromMinutes(5);
    /// <summary>Расхождение часов ТСД и службы, о котором стоит предупредить.</summary>
    private static readonly TimeSpan SkewWarning = TimeSpan.FromMinutes(2);

    public static void Map(RouteGroupBuilder g)
    {
        g.MapGet("/devices", (HttpContext http, Database db, SignaOptions o) =>
            ExchangePages.PageAsync(http, o, "devices", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                return await ListAsync(ds, lang, http.RequestAborted) + AppDownload.Render(http.Request.Host.Host, o.PanelPort, lang);
            }));

        g.MapPost("/devices/pair", async (HttpContext http, Database db, SignaOptions o, CertificateStore cert) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            return await ExchangePages.PageAsync(http, o, "devices", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                var hosts = Pairing.ServiceHosts(http.Request.Host.Host, o.ApiPort);
                // Внешний адрес — последним: на складе ТСД сначала пробует свою сеть.
                if (await ExternalAddress.LoadAsync(ds, http.RequestAborted) is { Length: > 0 } ext && !hosts.Contains(ext)) hosts = [.. hosts, ext];
                var code = await Pairing.CreateCodeAsync(ds, hosts, cert.Sha256, http.RequestAborted);
                return RenderPairing(code, cert.Sha256, lang);
            });
        });

        g.MapPost("/devices/{id:long}/revoke", async (HttpContext http, long id, Database db, DeviceAuth auth) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            if (db.DataSource is not { } ds) return Results.StatusCode(503);
            await using var c = await ds.OpenConnectionAsync(http.RequestAborted);
            await using var cmd = new NpgsqlCommand("""
                with d as (update device set state = 'disabled', disabled_at = now() where id = $1 and state = 'active' returning id, uuid),
                x as (update task_executor e set released_at = now() from d where e.device_id = d.id and e.released_at is null returning e.task_id),
                t as (update task set status = 'paused'
                      where id in (select task_id from x) and status = 'in_progress'
                        and not exists (select 1 from task_executor e2 where e2.task_id = task.id and e2.released_at is null
                                        and e2.device_id <> (select id from d)))
                insert into audit_log (actor, action, details) select 'panel', 'device.revoke', jsonb_build_object('device', d.id) from d
                returning (select uuid from d)
                """, c);
            cmd.Parameters.Add(new NpgsqlParameter { Value = id });
            if (await cmd.ExecuteScalarAsync(http.RequestAborted) is Guid uuid) auth.Forget(uuid);
            return Results.Redirect("/devices", permanent: false, preserveMethod: false);
        });

        g.MapGet("/settings", (HttpContext http, Database db, SignaOptions o) =>
            ExchangePages.PageAsync(http, o, "settings", db, ds => RenderSettingsAsync(ds, PanelEndpoints.ResolveLanguage(http, o), null, http.RequestAborted, o.ApiPort)));

        g.MapPost("/settings/op", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var kind = form["kind"].ToString();
            return await ExchangePages.PageAsync(http, o, "settings", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                var ok = true;
                var keys = OpSettings.Keys(kind);
                if (keys.Length == 0) ok = false;
                foreach (var key in keys)
                    ok &= await OpSettings.SaveAsync(ds, kind, key, form[key].ToString(), http.RequestAborted);
                var notice = ok ? $"<p class=\"note good\">{E(PanelText.Get("set.tz.saved", lang))}</p>" : ExchangePages.Notice(PanelText.Get("set.op.bad", lang), true);
                return await RenderSettingsAsync(ds, lang, notice, http.RequestAborted, o.ApiPort);
            });
        });

        g.MapPost("/settings/level", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var expert = form["level"] == "expert";
            return await ExchangePages.PageAsync(http, o, "settings", db, async ds =>
            {
                await OpSettings.SetExpertAsync(ds, expert, http.RequestAborted);
                return await RenderSettingsAsync(ds, PanelEndpoints.ResolveLanguage(http, o), null, http.RequestAborted, o.ApiPort);
            });
        });

        g.MapPost("/settings/show_plan", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var on = form["show_plan"] == "1";
            return await ExchangePages.PageAsync(http, o, "settings", db, async ds =>
            {
                await SaveShowPlanDefaultAsync(ds, on, http.RequestAborted);
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                return await RenderSettingsAsync(ds, lang, $"<p class=\"note good\">{E(PanelText.Get("set.tz.saved", lang))}</p>", http.RequestAborted, o.ApiPort);
            });
        });

        g.MapPost("/settings/external", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var text = form["address"].ToString();
            return await ExchangePages.PageAsync(http, o, "settings", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                var (value, error) = ExternalAddress.Parse(text, o.ApiPort);
                if (error != null) return await RenderSettingsAsync(ds, lang, ExchangePages.Notice(PanelText.Get(error, lang), true), http.RequestAborted, o.ApiPort, text);
                await ExternalAddress.SaveAsync(ds, value!, http.RequestAborted);
                return await RenderSettingsAsync(ds, lang, $"<p class=\"note good\">{E(PanelText.Get("set.tz.saved", lang))}</p>", http.RequestAborted, o.ApiPort);
            });
        });

        g.MapPost("/settings/timezone", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var id = form["tz"].ToString().Trim();
            return await ExchangePages.PageAsync(http, o, "settings", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                if (WarehouseTime.Find(id) == null)
                    return await RenderSettingsAsync(ds, lang, ExchangePages.Notice(PanelText.Format("set.tz.bad", lang, id), true), http.RequestAborted, o.ApiPort);
                await using (var c = await ds.OpenConnectionAsync(http.RequestAborted))
                    await WarehouseTime.SaveAsync(c, id, http.RequestAborted);
                PanelTime.Invalidate();
                await PanelTime.RefreshAsync(ds, http.RequestAborted);
                return await RenderSettingsAsync(ds, lang, $"<p class=\"note good\">{E(PanelText.Get("set.tz.saved", lang))}</p>", http.RequestAborted, o.ApiPort);
            });
        });
    }

    public static async Task<bool> ShowPlanDefaultAsync(NpgsqlDataSource ds, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("select " + TaskApi.ShowPlanDefaultSql, c);
        return (bool)(await cmd.ExecuteScalarAsync(ct))!;
    }

    /// <summary>
    /// «Показывать план на ТСД по умолчанию». Версия открытых инвентаризаций без своего значения растёт: ТСД, у которого
    /// задание уже загружено, получит его заново (GET tasks/{uuid}?version= перестанет отвечать unchanged).
    /// </summary>
    public static async Task SaveShowPlanDefaultAsync(NpgsqlDataSource ds, bool on, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand($$"""
            with old as (select {{TaskApi.ShowPlanDefaultSql}} as v),
            s as (insert into setting (key, scope, value) values ('{{TaskApi.ShowPlanDefaultKey}}', 'global', to_jsonb($1::boolean))
                  on conflict (key, scope) do update set value = excluded.value where setting.value <> excluded.value returning 1),
            t as (update task set version = version + 1
                  where kind = 'inventory' and status in ('new', 'in_progress', 'paused') and not (settings ? 'show_plan')
                    and (select v from old) <> $1 returning 1)
            insert into audit_log (actor, action, details)
            select 'panel', 'setting.show_plan_default', jsonb_build_object('value', $1::boolean) from s
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = on });
        await cmd.ExecuteNonQueryAsync(ct);
    }

    private static string E(string? s) => WebUtility.HtmlEncode(s ?? "");

    private static async Task<string> ListAsync(NpgsqlDataSource ds, string lang, CancellationToken ct)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        string F(string k, params object[] a) => E(PanelText.Format(k, lang, a));
        var zone = PanelTime.Zone;
        var sb = new StringBuilder();
        sb.Append("<div class=\"actions\"><form method=\"post\" action=\"/devices/pair\"><button type=\"submit\">").Append(T("dev.pair"))
          .Append("</button></form><span class=\"small\">").Append(F("dev.times", $"{zone.Id} (UTC{WarehouseTime.Offset(zone)})")).Append("</span></div>");

        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            select id, name, model, android, app_version, last_seen, state, battery, unsent, clock_skew_ms, device_tz, last_error, last_error_at,
                   scanner_preset, created_at
            from device order by state <> 'active', id
            """, c);
        var n = 0;
        await using (var r = await cmd.ExecuteReaderAsync(ct))
        {
            while (await r.ReadAsync(ct))
            {
                if (n++ == 0)
                {
                    sb.Append("<table class=\"grid\"><tr><th>").Append(T("dev.col.name")).Append("</th><th>").Append(T("dev.col.model"))
                      .Append("</th><th>").Append(T("dev.col.app")).Append("</th><th>").Append(T("dev.col.seen")).Append("</th><th>")
                      .Append(T("dev.col.state")).Append("</th><th>").Append(T("dev.col.info")).Append("</th><th></th></tr>");
                }
                var id = r.GetInt64(0);
                var state = r.GetString(6);
                sb.Append("<tr><td><b>").Append(E(r.GetString(1))).Append("</b></td><td>").Append(E(Str(r, 2)));
                if (Str(r, 3) is { } android) sb.Append("<br><span class=\"small\">").Append(F("dev.android", android)).Append("</span>");
                sb.Append("</td><td>").Append(E(Str(r, 4))).Append("</td><td>");
                if (r.IsDBNull(5)) sb.Append("<span class=\"small\">").Append(T("dev.seen.never")).Append("</span>");
                else
                {
                    var seen = r.GetDateTime(5);
                    var online = state == "active" && DateTime.UtcNow - seen < Online;
                    sb.Append("<span class=\"dot ").Append(online ? "ok" : "wait").Append("\"></span>").Append(E(PanelTime.Format(seen)));
                    if (online) sb.Append("<br><span class=\"small\">").Append(T("dev.online")).Append("</span>");
                }
                sb.Append("</td><td>").Append(state == "active" ? T("dev.state.active") : $"<span class=\"bad\">{T("dev.state." + state)}</span>").Append("</td><td class=\"small\">");
                var info = new List<string>();
                if (!r.IsDBNull(8) && r.GetInt32(8) > 0) info.Add($"<span class=\"warn\">{F("dev.unsent", r.GetInt32(8))}</span>");
                if (!r.IsDBNull(7)) info.Add(F("dev.battery", r.GetInt16(7)));
                if (!r.IsDBNull(9) && TimeSpan.FromMilliseconds(Math.Abs(r.GetInt64(9))) is var skew && skew > SkewWarning)
                    info.Add($"<span class=\"warn\">{F("dev.skew", Duration(skew))}</span>");
                if (Str(r, 10) is { } dtz && OffsetOf(dtz) is { } dOff && dOff != WarehouseTime.Offset(zone))
                    info.Add($"<span class=\"warn\">{F("dev.tz", dtz, $"{zone.Id} {WarehouseTime.Offset(zone)}")}</span>");
                if (Str(r, 11) is { } err)
                    info.Add(F("dev.error", r.IsDBNull(12) ? "—" : PanelTime.Format(r.GetDateTime(12)), err.Length > 300 ? err[..300] + "…" : err));
                sb.Append(string.Join("<br>", info)).Append("</td><td>");
                if (state == "active")
                    sb.Append("<form method=\"post\" action=\"/devices/").Append(id).Append("/revoke\" title=\"").Append(T("dev.revoke.hint"))
                      .Append("\"><button type=\"submit\" class=\"btn ghost\">").Append(T("dev.revoke")).Append("</button></form>");
                sb.Append("</td></tr>");
            }
        }
        if (n == 0) return sb.Append(ExchangePages.Notice(PanelText.Get("dev.empty", lang), false)).ToString();
        sb.Append("</table><p class=\"small\">").Append(T("dev.revoke.hint")).Append("</p>");
        return sb.ToString();
    }

    private static string RenderPairing(PairingCode code, string certSha256, string lang)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        string F(string k, params object[] a) => E(PanelText.Format(k, lang, a));
        var sb = new StringBuilder();
        sb.Append("<h2>").Append(T("dev.pair.title")).Append("</h2><p>").Append(T("dev.pair.hint")).Append("</p>");
        sb.Append("<div class=\"qr\">").Append(QrSvg(code.QrText)).Append("</div>");
        sb.Append("<p><b>").Append(F("dev.pair.code", Pairing.Pretty(code.Code))).Append("</b><br>")
          .Append(F("dev.pair.expires", PanelTime.Format(code.ExpiresAt))).Append("</p>");
        if (code.Hosts.Count == 0) sb.Append(ExchangePages.Notice(PanelText.Get("dev.pair.nohosts", lang), true));
        else sb.Append("<p class=\"small\">").Append(F("dev.pair.hosts", string.Join(", ", code.Hosts))).Append("</p>");
        sb.Append("<details class=\"small\"><summary>").Append(T("dev.pair.text")).Append("</summary><code class=\"fp\">")
          .Append(E(code.QrText)).Append("</code></details>");
        sb.Append("<p class=\"small\">").Append(T("status.cert")).Append(": <code class=\"fp\">").Append(E(CertificateStore.Pretty(certSha256)))
          .Append("</code></p><p><a class=\"btn\" href=\"/setup\">").Append(T("dev.pair.done")).Append("</a> <a class=\"btn ghost\" href=\"/devices\">").Append(T("dev.back")).Append("</a></p>");
        return sb.ToString();
    }

    /// <summary>QR как встроенный SVG (CSP панели запрещает data:-картинки и скрипты): квадраты одним путём.</summary>
    internal static string QrSvg(string text)
    {
        using var gen = new QRCodeGenerator();
        using var data = gen.CreateQrCode(text, QRCodeGenerator.ECCLevel.M);
        var m = data.ModuleMatrix;
        var size = m.Count;
        var path = new StringBuilder();
        for (var y = 0; y < size; y++)
        for (var x = 0; x < size; x++)
            if (m[y][x]) path.Append('M').Append(x).Append(' ').Append(y).Append("h1v1h-1z");
        return $"<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 {size} {size}\" width=\"300\" height=\"300\" shape-rendering=\"crispEdges\" role=\"img\" aria-label=\"QR\">" +
               $"<rect width=\"{size}\" height=\"{size}\" fill=\"#fff\"/><path fill=\"#000\" d=\"{path}\"/></svg>";
    }

    private static async Task<string> RenderSettingsAsync(NpgsqlDataSource ds, string lang, string? notice, CancellationToken ct, int apiPort, string? typed = null)
    {
        var showPlan = await ShowPlanDefaultAsync(ds, ct);
        Dictionary<string, OpSettings> ops;
        await using (var c = await ds.OpenConnectionAsync(ct)) ops = await OpSettings.LoadAllAsync(c, null, ct);
        return RenderSettings(lang, notice, showPlan, ops, await OpSettings.ExpertAsync(ds, ops, ct)) + ExternalCard(lang, typed ?? await ExternalAddress.LoadAsync(ds, ct), apiPort)
            + await OneCPages.SettingsCardAsync(ds, lang, ct);
    }

    /// <summary>«Работа через интернет»: внешний адрес и что сделать на роутере.</summary>
    private static string ExternalCard(string lang, string address, int apiPort)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        var own = Pairing.ServiceHosts(null, apiPort).FirstOrDefault() ?? ":" + apiPort;
        return $"""
            <section class="card"><h2>{T("ext.title")}</h2><p class="desc">{T("ext.hint")}</p>
            <ol class="small"><li>{T("ext.step.ip")}</li><li>{E(PanelText.Format("ext.step.port", lang, apiPort, own))}</li><li>{T("ext.step.save")}</li></ol>
            <form method="post" action="/settings/external"><label class="field">{T("ext.field")}<input name="address" maxlength="260" placeholder="84.54.70.10" value="{E(address)}"></label>
            <p class="small">{T("ext.warn")}</p><p><button type="submit">{T("set.tz.save")}</button></p></form></section>
            """;
    }

    private static readonly HashSet<string> OwnTexts =
        ["set.op.shortage.hint.shipment", "set.op.shortage.hint.receipt", "set.op.over.receipt", "set.op.comment.hint.receipt"];

    private static string RenderSettings(string lang, string? notice, bool showPlan, Dictionary<string, OpSettings> ops, bool expert)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        var zone = PanelTime.Zone;
        var now = TimeZoneInfo.ConvertTime(DateTimeOffset.UtcNow, zone).ToString("dd.MM.yyyy HH:mm", CultureInfo.InvariantCulture);
        var sb = new StringBuilder();
        sb.Append(notice).Append("<section class=\"card\"><h2>").Append(T("set.tz.title")).Append("</h2><p class=\"desc\">").Append(T("set.tz.hint"))
          .Append("</p><form method=\"post\" action=\"/settings/timezone\"><label class=\"field\">").Append(T("set.tz.field"))
          .Append("<input name=\"tz\" list=\"tzs\" required value=\"").Append(E(zone.Id)).Append("\"></label><datalist id=\"tzs\">");
        foreach (var z in new[] { "Asia/Tashkent", "Asia/Samarkand", "Asia/Almaty", "Asia/Bishkek", "Asia/Dushanbe", "Asia/Ashgabat", "Europe/Moscow", "Asia/Dubai", "UTC" })
            sb.Append("<option value=\"").Append(z).Append("\">");
        sb.Append("</datalist><p class=\"small\">").Append(E(PanelText.Format("set.tz.now", lang, now, WarehouseTime.Offset(zone))))
          .Append("</p><p><button type=\"submit\">").Append(T("set.tz.save")).Append("</button></p></form></section>");
        sb.Append("<section class=\"card\"><h2>").Append(T("set.plan.title")).Append("</h2><p class=\"desc\">").Append(T("set.plan.hint"))
          .Append("</p><form method=\"post\" action=\"/settings/show_plan\"><label class=\"check\"><input type=\"checkbox\" name=\"show_plan\" value=\"1\"")
          .Append(showPlan ? " checked" : "").Append("> ").Append(T("set.plan.field")).Append("</label><p><button type=\"submit\">")
          .Append(T("set.tz.save")).Append("</button></p></form></section>");
        // Уровень настроек (ADR-0013): простые — операции работают стандартно, экспертные — карточка на каждую операцию.
        sb.Append("<section class=\"card\"><h2>").Append(T("set.level.title")).Append("</h2><p class=\"desc\">").Append(T(expert ? "set.level.expert" : "set.level.simple"))
          .Append("</p><form method=\"post\" action=\"/settings/level\"><input type=\"hidden\" name=\"level\" value=\"").Append(expert ? "simple" : "expert")
          .Append("\"><p><button type=\"submit\" class=\"btn ghost\">").Append(T(expert ? "set.level.to_simple" : "set.level.to_expert")).Append("</button></p></form></section>");
        foreach (var kind in expert ? OpSettings.Exposed : [])
        {
            var op = ops[kind];
            // У приёмки и отгрузки часть подписей своя: «в документе» / «в заказе».
            string Own(string k) => OwnTexts.Contains($"{k}.{kind}") ? $"{k}.{kind}" : k;
            string Select(string key, string current) =>
                $"<label class=\"field\">{T(Own($"set.op.{key}"))}<select name=\"{key}\">" +
                string.Concat(OpSettings.Values(key).Select(v => $"<option value=\"{v}\"{(v == current ? " selected" : "")}>{T($"set.op.{key}.{v}")}</option>")) +
                $"</select></label><p class=\"small\">{T(Own($"set.op.{key}.hint"))}</p>";
            sb.Append("<section class=\"card\"><h2>").Append(T($"set.op.title.{kind}")).Append("</h2><p class=\"desc\">").Append(T("set.op.hint"))
              .Append("</p><form method=\"post\" action=\"/settings/op\"><input type=\"hidden\" name=\"kind\" value=\"").Append(kind).Append("\">")
              .Append(string.Concat(OpSettings.Keys(kind).Select(key => Select(key, op.Get(key))))).Append("<p><button type=\"submit\">").Append(T("set.tz.save"))
              .Append("</button></p></form></section>");
        }
        sb.Append(AuthPages.SettingsCard(lang));
        return sb.ToString();
    }

    private static string Duration(TimeSpan t) => t.TotalHours >= 1
        ? string.Create(CultureInfo.InvariantCulture, $"{(int)t.TotalHours} h {t.Minutes:D2} min")
        : string.Create(CultureInfo.InvariantCulture, $"{(int)t.TotalMinutes} min");

    /// <summary>Смещение «+03:00» из строки пояса ТСД («Europe/Moscow +03:00»).</summary>
    private static string? OffsetOf(string tz)
    {
        var i = tz.LastIndexOfAny(['+', '-']);
        return i >= 0 && tz.Length - i == 6 ? tz[i..] : null;
    }

    private static string? Str(NpgsqlDataReader r, int i) => r.IsDBNull(i) ? null : r.GetString(i);
}
