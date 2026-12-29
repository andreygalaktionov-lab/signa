using System.Net;
using System.Text;
using Npgsql;
using Signa.Service.Hosting;
using Signa.Service.Security;

namespace Signa.Service.Panel;

/// <summary>
/// «Пользователи» (docs/spec/web-panel.md §5): кладовщики и администраторы — имя, роль, PIN (4–6 цифр, хранится
/// медленным хешем PBKDF2), бейдж (необязательно), язык ТСД, действует/отключён. Изменения уходят на ТСД через sync
/// (поток base, users): триггер rev на app_user. Отключённый пользователь приходит на ТСД как deleted.
/// PIN уникален среди действующих: ТСД входит по одному PIN, без выбора имени.
/// </summary>
public static class UsersPages
{
    /// <summary>Роли, которые можно выбрать. senior из старых баз показывается в списке, при правке становится picker (ADR-0009).</summary>
    public static readonly string[] Roles = ["picker", "admin"];
    private const int MaxName = 100;

    public sealed record UserForm(long? Id, string Name, string Role, string Lang, bool Active, string Pin, string Badge, bool ClearBadge);

    public static void Map(RouteGroupBuilder g)
    {
        g.MapGet("/users", (HttpContext http, Database db, SignaOptions o) =>
            ExchangePages.PageAsync(http, o, "users", db, ds => ListAsync(ds, PanelEndpoints.ResolveLanguage(http, o), ListNotice(http, PanelEndpoints.ResolveLanguage(http, o)), http.RequestAborted)));

        g.MapGet("/users/new", (HttpContext http, Database db, SignaOptions o) =>
            ExchangePages.PageAsync(http, o, "users", db, _ =>
                Task.FromResult(RenderForm(new UserForm(null, "", "picker", o.DefaultLanguage, true, "", "", false), false, false,
                    PanelEndpoints.ResolveLanguage(http, o), null))));

        g.MapGet("/users/{id:long}", (HttpContext http, long id, Database db, SignaOptions o) =>
            ExchangePages.PageAsync(http, o, "users", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                await using var c = await ds.OpenConnectionAsync(http.RequestAborted);
                await using var cmd = new NpgsqlCommand("select name, role, lang, active, pin_hash is not null, badge_hash is not null from app_user where id = $1 and not deleted", c);
                cmd.Parameters.Add(new NpgsqlParameter { Value = id });
                await using var r = await cmd.ExecuteReaderAsync(http.RequestAborted);
                if (!await r.ReadAsync(http.RequestAborted)) return ExchangePages.Notice(PanelText.Get("users.not_found", lang), true);
                var f = new UserForm(id, r.GetString(0), r.GetString(1), r.GetString(2), r.GetBoolean(3), "", "", false);
                return RenderForm(f, r.GetBoolean(4), r.GetBoolean(5), lang, null);
            }));

        g.MapPost("/users/save", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var f = new UserForm(
                long.TryParse(form["id"], out var id) ? id : null,
                form["name"].ToString().Trim(), form["role"].ToString(), form["lang"].ToString(), form["active"] == "1",
                form["pin"].ToString().Trim(), form["badge"].ToString().Trim(), form["clear_badge"] == "1");
            string? saved = null;
            var page = await ExchangePages.PageAsync(http, o, "users", db, async ds =>
            {
                var lang = PanelEndpoints.ResolveLanguage(http, o);
                var (error, hasPin, hasBadge) = await SaveAsync(ds, f, http.RequestAborted);
                if (error != null) return RenderForm(f with { Pin = "" }, hasPin, hasBadge, lang, ExchangePages.Notice(PanelText.Get(error, lang), true));
                saved = "ok";
                return "";
            });
            return saved != null ? Results.Redirect(form["next"] == "setup" ? "/setup" : "/users?saved=1", permanent: false, preserveMethod: false) : page;
        });

        g.MapPost("/users/{id:long}/active", async (HttpContext http, long id, Database db) =>
        {
            if (!ExchangePages.SameOrigin(http)) return Results.StatusCode(403);
            if (db.DataSource is not { } ds) return Results.StatusCode(503);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            var on = form["on"] == "1";
            await using var c = await ds.OpenConnectionAsync(http.RequestAborted);
            await using var tx = await c.BeginTransactionAsync(http.RequestAborted);
            if (on)
            {
                // Включение: бейдж не должен совпасть с действующим. PIN по соленым хешам не сравнить — совпадение PIN
                // ловит ТСД (вход по PIN, подошли двое — отказ с просьбой сменить PIN в панели).
                await using var q = new NpgsqlCommand("select badge_hash from app_user where id = $1 and not deleted", c, tx);
                q.Parameters.Add(new NpgsqlParameter { Value = id });
                if (await q.ExecuteScalarAsync(http.RequestAborted) is string badge && await BadgeTakenAsync(c, tx, badge, id, http.RequestAborted))
                    return Results.Redirect("/users?conflict=1", permanent: false, preserveMethod: false);
            }
            await using (var cmd = new NpgsqlCommand("""
                with u as (update app_user set active = $2, updated_at = now() where id = $1 and not deleted and active <> $2 and ext_id is null returning id)
                insert into audit_log (actor, action, details) select 'panel', $3, jsonb_build_object('user', u.id) from u
                """, c, tx))
            {
                cmd.Parameters.Add(new NpgsqlParameter { Value = id });
                cmd.Parameters.Add(new NpgsqlParameter { Value = on });
                cmd.Parameters.Add(new NpgsqlParameter { Value = on ? "user.activate" : "user.deactivate" });
                await cmd.ExecuteNonQueryAsync(http.RequestAborted);
            }
            await tx.CommitAsync(http.RequestAborted);
            return Results.Redirect("/users", permanent: false, preserveMethod: false);
        });
    }

    /// <summary>Создать или изменить. Ошибка — ключ словаря панели; вместе с ней — есть ли уже PIN и бейдж (для формы).</summary>
    public static async Task<(string? Error, bool HasPin, bool HasBadge)> SaveAsync(NpgsqlDataSource ds, UserForm f, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        bool hasPin = false, hasBadge = false;
        if (f.Id is { } existing)
        {
            await using var q = new NpgsqlCommand("select pin_hash is not null, badge_hash is not null, ext_id is not null from app_user where id = $1 and not deleted for update", c, tx);
            q.Parameters.Add(new NpgsqlParameter { Value = existing });
            await using var r = await q.ExecuteReaderAsync(ct);
            if (!await r.ReadAsync(ct)) return ("users.not_found", false, false);
            (hasPin, hasBadge) = (r.GetBoolean(0), r.GetBoolean(1));
            if (r.GetBoolean(2)) return ("users.err.from_1c", hasPin, hasBadge); // ведёт 1С: следующий обмен вернул бы всё назад
        }
        if (f.Name.Length == 0) return ("users.err.name", hasPin, hasBadge);
        if (f.Name.Length > MaxName) return ("users.err.name_long", hasPin, hasBadge);
        if (!Roles.Contains(f.Role)) return ("users.err.role", hasPin, hasBadge);
        if (!PanelText.IsSupported(f.Lang)) return ("users.err.lang", hasPin, hasBadge);
        if (f.Pin.Length > 0 && !PinHash.IsValidPin(f.Pin)) return ("users.err.pin", hasPin, hasBadge);
        if (f.Pin.Length == 0 && !hasPin) return ("users.err.pin_required", hasPin, hasBadge);
        if (f.Badge.Length > 64) return ("users.err.badge", hasPin, hasBadge);

        // Сериализация правок пользователей: проверка уникальности PIN и запись — без гонки двух вкладок панели.
        await LockAsync(c, tx, ct);
        if (f.Active && f.Pin.Length > 0 && await PinTakenAsync(c, tx, f.Pin, f.Id, ct)) return ("users.err.pin_taken", hasPin, hasBadge);
        var badgeHash = f.Badge.Length > 0 ? PinHash.BadgeHash(f.Badge) : null;
        if (f.Active && badgeHash != null && await BadgeTakenAsync(c, tx, badgeHash, f.Id, ct)) return ("users.err.badge_taken", hasPin, hasBadge);

        var pinHash = f.Pin.Length > 0 ? PinHash.Hash(f.Pin) : null;
        await using var cmd = f.Id == null
            ? new NpgsqlCommand("""
                with u as (insert into app_user (name, role, lang, active, pin_hash, badge_hash) values ($1, $2, $3, $4, $5, $6) returning id)
                insert into audit_log (actor, action, details) select 'panel', 'user.create', jsonb_build_object('user', u.id) from u
                """, c, tx)
            : new NpgsqlCommand("""
                with u as (
                    update app_user set name = $1, role = $2, lang = $3, active = $4, pin_hash = coalesce($5, pin_hash),
                           badge_hash = case when $8 then null else coalesce($6, badge_hash) end, updated_at = now()
                    where id = $7 returning id)
                insert into audit_log (actor, action, details)
                select 'panel', 'user.update', jsonb_build_object('user', u.id, 'pin', $5 is not null, 'badge', $6 is not null or $8) from u
                """, c, tx);
        cmd.Parameters.Add(new NpgsqlParameter { Value = f.Name });
        cmd.Parameters.Add(new NpgsqlParameter { Value = f.Role });
        cmd.Parameters.Add(new NpgsqlParameter { Value = f.Lang });
        cmd.Parameters.Add(new NpgsqlParameter { Value = f.Active });
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)pinHash ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text });
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)badgeHash ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text });
        if (f.Id != null)
        {
            cmd.Parameters.Add(new NpgsqlParameter { Value = f.Id.Value });
            cmd.Parameters.Add(new NpgsqlParameter { Value = f.ClearBadge && badgeHash == null });
        }
        await cmd.ExecuteNonQueryAsync(ct);
        await tx.CommitAsync(ct);
        return (null, hasPin, hasBadge);
    }

    internal static async Task LockAsync(NpgsqlConnection c, NpgsqlTransaction tx, CancellationToken ct)
    {
        await using var lk = new NpgsqlCommand("select pg_advisory_xact_lock(hashtext('signa.app_user'))", c, tx);
        await lk.ExecuteNonQueryAsync(ct);
    }

    /// <summary>PIN совпадает с PIN другого действующего пользователя: PBKDF2 у каждого (их единицы, проверка — в панели, не на ТСД).</summary>
    internal static async Task<bool> PinTakenAsync(NpgsqlConnection c, NpgsqlTransaction tx, string pin, long? except, CancellationToken ct)
    {
        foreach (var h in await OtherHashesAsync(c, tx, except, ct))
            if (PinHash.Verify(pin, h)) return true;
        return false;
    }

    private static async Task<List<string>> OtherHashesAsync(NpgsqlConnection c, NpgsqlTransaction tx, long? except, CancellationToken ct)
    {
        await using var q = new NpgsqlCommand("select pin_hash from app_user where active and not deleted and pin_hash is not null and id <> coalesce($1, 0)", c, tx);
        q.Parameters.Add(new NpgsqlParameter { Value = (object?)except ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Bigint });
        var list = new List<string>();
        await using var r = await q.ExecuteReaderAsync(ct);
        while (await r.ReadAsync(ct)) list.Add(r.GetString(0));
        return list;
    }

    private static async Task<bool> BadgeTakenAsync(NpgsqlConnection c, NpgsqlTransaction tx, string badgeHash, long? except, CancellationToken ct)
    {
        await using var q = new NpgsqlCommand("select exists (select 1 from app_user where badge_hash = $1 and active and not deleted and id <> coalesce($2, 0))", c, tx);
        q.Parameters.Add(new NpgsqlParameter { Value = badgeHash });
        q.Parameters.Add(new NpgsqlParameter { Value = (object?)except ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Bigint });
        return (bool)(await q.ExecuteScalarAsync(ct))!;
    }

    private static string E(string? s) => WebUtility.HtmlEncode(s ?? "");

    private static async Task<string> ListAsync(NpgsqlDataSource ds, string lang, string? notice, CancellationToken ct)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        var sb = new StringBuilder(notice);
        sb.Append("<div class=\"actions\"><a class=\"btn\" href=\"/users/new\">").Append(T("users.add")).Append("</a><span class=\"small\">")
          .Append(T("users.sync_hint")).Append("</span></div>");
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            select id, name, role, lang, active, pin_hash is not null, badge_hash is not null, updated_at
            from app_user where not deleted order by not active, name, id
            """, c);
        var n = 0;
        await using (var r = await cmd.ExecuteReaderAsync(ct))
        {
            while (await r.ReadAsync(ct))
            {
                if (n++ == 0)
                    sb.Append("<table class=\"grid\"><tr><th>").Append(T("users.col.name")).Append("</th><th>").Append(T("users.col.role"))
                      .Append("</th><th>").Append(T("users.col.login")).Append("</th><th>").Append(T("users.col.lang")).Append("</th><th>")
                      .Append(T("users.col.state")).Append("</th><th>").Append(T("users.col.changed")).Append("</th><th></th></tr>");
                var id = r.GetInt64(0);
                var active = r.GetBoolean(4);
                var login = new List<string>();
                if (r.GetBoolean(5)) login.Add(T("users.login.pin"));
                if (r.GetBoolean(6)) login.Add(T("users.login.badge"));
                sb.Append("<tr").Append(active ? "" : " class=\"off\"").Append("><td><a href=\"/users/").Append(id).Append("\"><b>").Append(E(r.GetString(1)))
                  .Append("</b></a></td><td>").Append(T("users.role." + r.GetString(2))).Append("</td><td>").Append(string.Join(", ", login))
                  .Append("</td><td>").Append(T("lang." + r.GetString(3))).Append("</td><td>").Append(active ? T("users.active") : T("users.inactive"))
                  .Append("</td><td class=\"small\">").Append(E(PanelTime.Format(r.GetDateTime(7)))).Append("</td><td>")
                  .Append("<form class=\"inline\" method=\"post\" action=\"/users/").Append(id).Append("/active\"><input type=\"hidden\" name=\"on\" value=\"")
                  .Append(active ? "0" : "1").Append("\"><button type=\"submit\" class=\"btn ghost\">").Append(active ? T("users.deactivate") : T("users.activate"))
                  .Append("</button></form></td></tr>");
            }
        }
        if (n == 0) return sb.Append(ExchangePages.Notice(PanelText.Get("users.empty", lang), false)).ToString();
        return sb.Append("</table>").ToString();
    }

    private static string RenderForm(UserForm f, bool hasPin, bool hasBadge, string lang, string? notice)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        var sb = new StringBuilder(notice);
        sb.Append("<section class=\"card\"><h2>").Append(f.Id == null ? T("users.new") : E(f.Name)).Append("</h2>")
          .Append("<form method=\"post\" action=\"/users/save\">");
        if (f.Id != null) sb.Append("<input type=\"hidden\" name=\"id\" value=\"").Append(f.Id).Append("\">");
        sb.Append("<label class=\"field\">").Append(T("users.col.name")).Append("<input name=\"name\" required maxlength=\"").Append(MaxName)
          .Append("\" value=\"").Append(E(f.Name)).Append("\"></label>");
        sb.Append("<label class=\"field\">").Append(T("users.col.role")).Append("<select name=\"role\">");
        foreach (var role in Roles)
            sb.Append("<option value=\"").Append(role).Append('"').Append(role == f.Role ? " selected" : "").Append('>').Append(T("users.role." + role)).Append("</option>");
        sb.Append("</select></label><p class=\"small\">").Append(T("users.role.hint")).Append("</p>");
        sb.Append("<label class=\"field\">").Append(T(hasPin ? "users.pin.change" : "users.pin")).Append("<input name=\"pin\" inputmode=\"numeric\" autocomplete=\"off\" pattern=\"[0-9]{4,6}\" maxlength=\"6\"")
          .Append(hasPin ? "" : " required").Append("></label>");
        sb.Append("<label class=\"field\">").Append(T(hasBadge ? "users.badge.change" : "users.badge")).Append("<input name=\"badge\" autocomplete=\"off\" maxlength=\"64\"></label>");
        if (hasBadge) sb.Append("<label class=\"check\"><input type=\"checkbox\" name=\"clear_badge\" value=\"1\"> ").Append(T("users.badge.clear")).Append("</label>");
        sb.Append("<label class=\"field\">").Append(T("users.col.lang")).Append("<select name=\"lang\">");
        foreach (var l in PanelText.Languages)
            sb.Append("<option value=\"").Append(l).Append('"').Append(l == f.Lang ? " selected" : "").Append('>').Append(T("lang." + l)).Append("</option>");
        sb.Append("</select></label>");
        sb.Append("<label class=\"check\"><input type=\"checkbox\" name=\"active\" value=\"1\"").Append(f.Active ? " checked" : "").Append("> ")
          .Append(T("users.active")).Append("</label>");
        sb.Append("<p><button type=\"submit\">").Append(T("users.save")).Append("</button> <a class=\"btn ghost\" href=\"/users\">").Append(T("dev.back"))
          .Append("</a></p></form></section>");
        return sb.ToString();
    }

    /// <summary>Сообщение над списком после сохранения или конфликта при включении.</summary>
    internal static string? ListNotice(HttpContext http, string lang) =>
        http.Request.Query["saved"] == "1" ? $"<p class=\"note good\">{E(PanelText.Get("users.saved", lang))}</p>"
        : http.Request.Query["conflict"] == "1" ? ExchangePages.Notice(PanelText.Get("users.err.activate_conflict", lang), true)
        : null;
}
