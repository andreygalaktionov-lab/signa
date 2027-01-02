using System.Globalization;
using System.Net;
using System.Text;
using Microsoft.AspNetCore.Http.Features;
using Npgsql;
using Signa.Exchange;
using Signa.Exchange.Excel;
using Signa.Exchange.Export;
using Signa.Exchange.Import;
using Signa.Service.Hosting;

namespace Signa.Service.Panel;

/// <summary>
/// Обмен через Excel в панели (contracts/excel-v1.md): загрузка с предпросмотром и ошибками, шаблоны, выгрузки;
/// список заданий с выгрузкой результата. Страницы — серверный рендер строкой, как вся панель.
/// </summary>
public static class ExchangePages
{
    private const int ShownErrors = 200;
    private const int ShownTasks = 200;
    private const long MaxUpload = 100L * 1024 * 1024;

    private static readonly string[] ItemCounts =
    [
        "items_new", "items_updated", "items_unchanged", "items_deleted", "barcodes_new", "barcodes_updated", "barcodes_deleted",
        "packages_new", "packages_updated", "variants_new",
    ];

    private static readonly string[] TaskCounts =
        ["tasks_new", "tasks_updated", "tasks_unchanged", "lines_total", "lines_new", "lines_updated", "lines_removed", "items_created"];

    public static void Map(RouteGroupBuilder g)
    {
        g.MapGet("/exchange", async (HttpContext http, Database db, SignaOptions o) =>
            await PageAsync(http, o, "exchange", db, ds => ExchangeBodyAsync(http, ds, o)));

        g.MapPost("/exchange/upload", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!SameOrigin(http)) return Forbidden(http, o);
            if (http.Features.Get<IHttpMaxRequestBodySizeFeature>() is { IsReadOnly: false } limit) limit.MaxRequestBodySize = MaxUpload;
            var lang = PanelEndpoints.ResolveLanguage(http, o);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            ImportKinds.TryParse(form["kind"], out var kind);
            var file = form.Files["file"];
            if (db.DataSource is not { } ds) return Message(http, o, "exchange", PanelText.Get("db.wait", lang), true);
            if (file == null || file.Length == 0) return Message(http, o, "exchange", PanelText.Get("xl.no_file", lang), true);
            StoredFile stored;
            try
            {
                await using var s = file.OpenReadStream();
                stored = await Importer(ds, o).StoreAsync(s, file.FileName, http.RequestAborted);
            }
            catch (Signa.Exchange.Excel.ImportFileException e)
            {
                return Message(http, o, "exchange", ExchangeText.Format(e.Key, lang, e.Args), true);
            }
            var del = form["delete_missing"] == "1" ? "&del=1" : "";
            return Results.Redirect($"/exchange/preview?kind={kind.Slug()}&f={stored.Sha256}{del}", permanent: false, preserveMethod: false);
        });

        g.MapGet("/exchange/preview", async (HttpContext http, Database db, SignaOptions o) =>
            await PageAsync(http, o, "exchange", db, async ds =>
            {
                var (kind, file, opts) = Args(http, ds, o);
                if (file == null) return Notice(PanelText.Get("xl.not_found", opts.Lang), true);
                var report = await Importer(ds, o).PreviewAsync(kind, file, opts, http.RequestAborted);
                return RenderReport(report, opts, committed: false);
            }));

        g.MapPost("/exchange/commit", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (!SameOrigin(http)) return Forbidden(http, o);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            return await PageAsync(http, o, "exchange", db, async ds =>
            {
                ImportKinds.TryParse(form["kind"], out var kind);
                var opts = new ImportOptions { DeleteMissing = form["del"] == "1", Lang = PanelEndpoints.ResolveLanguage(http, o) };
                var file = Importer(ds, o).Find(form["f"]);
                if (file == null) return Notice(PanelText.Get("xl.not_found", opts.Lang), true);
                var report = await Importer(ds, o).CommitAsync(kind, file, opts, http.RequestAborted);
                return RenderReport(report, opts, committed: true) + $"<p><a class=\"btn ghost\" href=\"/setup\">{E(PanelText.Get("setup.back", opts.Lang))}</a></p>";
            });
        });

        g.MapGet("/exchange/marked", async (HttpContext http, Database db, SignaOptions o) =>
        {
            if (db.DataSource is not { } ds) return Results.StatusCode(503);
            var (kind, file, opts) = Args(http, ds, o);
            if (file == null) return Results.NotFound();
            var report = await Importer(ds, o).PreviewAsync(kind, file, opts, http.RequestAborted);
            var name = Path.GetFileNameWithoutExtension(file.FileName) + "_" + ExchangeText.Get("col.error", opts.Lang) + ".xlsx";
            return Download(s => MarkedFile.WriteAsync(file, kind, report, opts.Lang, s, http.RequestAborted), name);
        });

        g.MapGet("/exchange/template/{kind}", (HttpContext http, string kind, SignaOptions o) =>
        {
            ImportKinds.TryParse(kind, out var k);
            var lang = http.Request.Query["file_lang"].ToString();
            if (!PanelText.IsSupported(lang)) lang = PanelEndpoints.ResolveLanguage(http, o);
            return Download(s => Templates.WriteAsync(k, lang, s, http.RequestAborted), Templates.FileName(k, lang));
        });

        g.MapGet("/exchange/barcodes", (HttpContext http, Database db, SignaOptions o) =>
        {
            if (db.DataSource is not { } ds) return Results.StatusCode(503);
            var lang = PanelEndpoints.ResolveLanguage(http, o);
            return Download(s => BarcodesExport.WriteAsync(ds, lang, s, http.RequestAborted), BarcodesExport.FileName(lang));
        });

        g.MapGet("/tasks", async (HttpContext http, Database db, SignaOptions o) =>
            await PageAsync(http, o, "tasks", db, ds => TasksBodyAsync(ds, PanelEndpoints.ResolveLanguage(http, o), http.RequestAborted)));

        g.MapGet("/tasks/{id:long}", async (HttpContext http, long id, Database db, SignaOptions o) =>
            await PageAsync(http, o, "tasks", db, ds => TaskCardAsync(ds, id, PanelEndpoints.ResolveLanguage(http, o), http.Request.Query["saved"] == "1", http.RequestAborted)));

        g.MapPost("/tasks/{id:long}/show_plan", async (HttpContext http, long id, Database db, SignaOptions o) =>
        {
            if (!SameOrigin(http)) return Forbidden(http, o);
            if (db.DataSource is not { } ds) return Results.StatusCode(503);
            var form = await http.Request.ReadFormAsync(http.RequestAborted);
            bool? value = form["show_plan"].ToString() switch { "1" => true, "0" => false, _ => null };
            await SetShowPlanAsync(ds, id, value, http.RequestAborted);
            return Results.Redirect($"/tasks/{id}?saved=1", permanent: false, preserveMethod: false);
        });

        g.MapPost("/tasks/{id:long}/release", async (HttpContext http, long id, Database db) =>
        {
            if (!SameOrigin(http)) return Results.StatusCode(403);
            if (db.DataSource is not { } ds) return Results.StatusCode(503);
            await Signa.Service.Api.TaskApi.ReleaseAllAsync(ds, id, http.RequestAborted);
            return Results.Redirect("/tasks/" + id, permanent: false, preserveMethod: false);
        });

        g.MapGet("/tasks/{id:long}/result", async (HttpContext http, long id, Database db, SignaOptions o) =>
        {
            if (db.DataSource is not { } ds) return Results.StatusCode(503);
            var lang = PanelEndpoints.ResolveLanguage(http, o);
            TaskResultExport.TaskHead? head;
            await using (var c = await ds.OpenConnectionAsync(http.RequestAborted))
                head = await TaskResultExport.HeadAsync(c, id, http.RequestAborted);
            if (head == null) return Results.NotFound();
            return Download(s => TaskResultExport.WriteAsync(ds, head, lang, s, http.RequestAborted), TaskResultExport.FileName(head, lang));
        });
    }

    private const string Xlsx = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    /// <summary>
    /// Файл пишется строками в буфер (до 32 КБ в памяти, дальше — временный файл) и отдаётся целиком: в конце .xlsx
    /// zip дописывает оглавление синхронно, а Kestrel синхронную запись в ответ запрещает. Заодно ошибка посреди
    /// выгрузки даёт 500, а не обрезанный файл.
    /// </summary>
    private static IResult Download(Func<Stream, Task> write, string fileName) => Results.Stream(async body =>
    {
        await using var buffer = new Microsoft.AspNetCore.WebUtilities.FileBufferingWriteStream();
        await write(buffer);
        await buffer.DrainBufferAsync(body);
    }, Xlsx, fileName);

    private static ImportService Importer(NpgsqlDataSource ds, SignaOptions o) => new(ds, o.InboxDir);

    private static (ImportKind, StoredFile?, ImportOptions) Args(HttpContext http, NpgsqlDataSource ds, SignaOptions o)
    {
        var q = http.Request.Query;
        ImportKinds.TryParse(q["kind"], out var kind);
        var opts = new ImportOptions { DeleteMissing = q["del"] == "1", Lang = PanelEndpoints.ResolveLanguage(http, o) };
        return (kind, Importer(ds, o).Find(q["f"]), opts);
    }

    /// <summary>Защита от отправки формы с чужой страницы: Origin (или Referer) должен совпадать с адресом панели.</summary>
    internal static bool SameOrigin(HttpContext http)
    {
        var origin = http.Request.Headers.Origin.ToString();
        if (string.IsNullOrEmpty(origin)) origin = http.Request.Headers.Referer.ToString();
        if (string.IsNullOrEmpty(origin)) return true; // браузер не прислал ни того, ни другого; панель и так только в локальной сети
        return Uri.TryCreate(origin, UriKind.Absolute, out var u)
               && string.Equals(u.Authority, http.Request.Host.Value, StringComparison.OrdinalIgnoreCase);
    }

    private static IResult Forbidden(HttpContext http, SignaOptions o)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        var html = PanelEndpoints.Layout(lang, "exchange", "/exchange", Notice(PanelText.Get("origin.bad", lang), true));
        return Results.Content(html, "text/html; charset=utf-8", Encoding.UTF8, StatusCodes.Status403Forbidden);
    }

    private static IResult Message(HttpContext http, SignaOptions o, string section, string text, bool error)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        return Html(PanelEndpoints.Layout(lang, section, "/" + section, Notice(text, error) + BackLink(lang)));
    }

    internal static async Task<IResult> PageAsync(HttpContext http, SignaOptions o, string section, Database db, Func<NpgsqlDataSource, Task<string>> body)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        string content;
        if (db.DataSource is { } ds)
        {
            await PanelTime.RefreshAsync(ds, http.RequestAborted);
            content = await body(ds);
        }
        else content = Notice(PanelText.Get("db.wait", lang), false);
        return Html(PanelEndpoints.Layout(lang, section, PanelEndpoints.PathWithoutLang(http), content));
    }

    private static IResult Html(string html) => Results.Text(html, "text/html; charset=utf-8", Encoding.UTF8);

    private static string E(string? s) => WebUtility.HtmlEncode(s ?? "");

    internal static string Notice(string text, bool error) => $"<p class=\"note{(error ? " bad" : "")}\">{E(text)}</p>";

    private static string BackLink(string lang) => $"<p><a class=\"btn ghost\" href=\"/exchange\">{E(PanelText.Get("xl.preview.cancel", lang))}</a></p>";

    private static string Local(DateTimeOffset t) => PanelTime.Format(t);

    // ------------------------------------------------------------------ страницы

    private static async Task<string> ExchangeBodyAsync(HttpContext http, NpgsqlDataSource ds, SignaOptions o)
    {
        var lang = PanelEndpoints.ResolveLanguage(http, o);
        string T(string k) => E(PanelText.Get(k, lang));
        var sb = new StringBuilder();
        sb.Append("<div class=\"cards\">");
        foreach (var kind in new[] { ImportKind.Items, ImportKind.Tasks })
        {
            var slug = kind.Slug();
            sb.Append("<section class=\"card\"><h2>").Append(T($"xl.{slug}.title")).Append("</h2><p class=\"desc\">").Append(T($"xl.{slug}.hint")).Append("</p>")
              .Append("<form method=\"post\" action=\"/exchange/upload\" enctype=\"multipart/form-data\">")
              .Append("<input type=\"hidden\" name=\"kind\" value=\"").Append(slug).Append("\">")
              .Append("<label class=\"field\">").Append(T("xl.file"))
              .Append("<input type=\"file\" name=\"file\" required accept=\".xlsx,.xlsm,.xls,.xlsb,.csv\"></label>");
            if (kind == ImportKind.Items)
                sb.Append("<label class=\"check\"><input type=\"checkbox\" name=\"delete_missing\" value=\"1\"> ").Append(T("xl.delete_missing")).Append("</label>");
            sb.Append("<p><button type=\"submit\">").Append(T("xl.upload")).Append("</button></p></form><p class=\"small\">").Append(T("xl.template"));
            foreach (var l in PanelText.Languages)
                sb.Append(" <a href=\"/exchange/template/").Append(slug).Append("?file_lang=").Append(l).Append("\">").Append(E(Templates.FileName(kind, l))).Append("</a>");
            sb.Append("</p></section>");
        }
        sb.Append("<section class=\"card\"><h2>").Append(T("xl.barcodes.title")).Append("</h2><p class=\"desc\">").Append(T("xl.barcodes.hint"))
          .Append("</p><p><a class=\"btn ghost\" href=\"/exchange/barcodes\">").Append(T("xl.barcodes.download")).Append("</a></p></section></div>");

        var recent = await Importer(ds, o).RecentAsync(20, http.RequestAborted);
        if (recent.Count > 0)
        {
            sb.Append("<h2>").Append(T("xl.recent")).Append("</h2><table class=\"grid\"><tr><th>").Append(T("xl.col.when")).Append("</th><th>")
              .Append(T("xl.col.kind")).Append("</th><th>").Append(T("xl.col.file")).Append("</th><th class=\"num\">").Append(T("xl.col.rows"))
              .Append("</th><th>").Append(T("xl.col.result")).Append("</th></tr>");
            foreach (var b in recent)
            {
                var keys = b.Kind == ImportKind.Items ? ItemCounts : TaskCounts;
                var parts = keys.Where(k => b.Counts.GetValueOrDefault(k) > 0 && !k.EndsWith("unchanged") && k != "lines_total")
                    .Select(k => $"{PanelText.Get("xl.count." + k, lang)}: {b.Counts[k]}").ToList();
                if (b.Counts.GetValueOrDefault("error_rows") > 0)
                    parts.Add(PanelText.Format("xl.preview.error_rows", lang, b.Counts["error_rows"]).Split('—')[0].Trim());
                sb.Append("<tr><td>").Append(Local(b.At)).Append("</td><td>").Append(T("xl.kind." + b.Kind.Slug())).Append("</td><td>").Append(E(b.FileName))
                  .Append("</td><td class=\"num\">").Append(b.Rows).Append("</td><td>").Append(E(string.Join(" · ", parts))).Append("</td></tr>");
            }
            sb.Append("</table>");
        }
        return sb.ToString();
    }

    private static string RenderReport(ImportReport r, ImportOptions opts, bool committed)
    {
        var lang = opts.Lang;
        string T(string k) => E(PanelText.Get(k, lang));
        string F(string k, params object?[] a) => E(PanelText.Format(k, lang, a!));
        var sb = new StringBuilder();
        sb.Append("<h2>").Append(F("xl.preview.title", r.FileName)).Append("</h2>");
        if (r.FileError is { } fe)
        {
            sb.Append(Notice(fe.Text(lang), true)).Append(BackLink(lang));
            return sb.ToString();
        }
        if (r.Committed) sb.Append("<p class=\"note good\">").Append(T("xl.done")).Append("</p>");
        else if (r.AlreadyLoaded)
            sb.Append(Notice(PanelText.Format("xl.preview.already", lang, r.LoadedAt is { } at ? Local(at) : "—"), false));

        sb.Append("<p>").Append(F("xl.preview.rows", r.Rows));
        if (r.ErrorRows > 0) sb.Append("<br><span class=\"bad\">").Append(F("xl.preview.error_rows", r.ErrorRows)).Append("</span>");
        if (r.Warnings > 0) sb.Append("<br><span class=\"warn\">").Append(F("xl.preview.warnings", r.Warnings)).Append("</span>");
        sb.Append("</p>");

        if (!r.Committed && r.Sample.Count > 0)
        {
            if (r.Guessed) sb.Append(Notice(PanelText.Get("xl.preview.guessed", lang), false));
            sb.Append("<table class=\"grid narrow\"><caption>").Append(T("xl.preview.sample")).Append("</caption><tr>");
            foreach (var k in r.SampleColumns)
                sb.Append("<th>").Append(E(ExchangeText.Get(FileLayout.Items.Column(k).TextKey, lang))).Append("</th>");
            sb.Append("</tr>");
            foreach (var row in r.Sample)
            {
                sb.Append("<tr>");
                foreach (var v in row) sb.Append("<td>").Append(E(v ?? "")).Append("</td>");
                sb.Append("</tr>");
            }
            sb.Append("</table>");
        }

        if (!r.AlreadyLoaded || r.Committed)
        {
            var keys = (r.Kind == ImportKind.Items ? ItemCounts : TaskCounts).Where(r.Counts.ContainsKey).ToList();
            if (keys.Count > 0)
            {
                sb.Append("<table class=\"grid narrow\"><caption>").Append(T("xl.preview.will")).Append("</caption>");
                foreach (var k in keys)
                    sb.Append("<tr><td>").Append(T("xl.count." + k)).Append("</td><td class=\"num\">").Append(r.Counts[k].ToString("N0", CultureInfo.InvariantCulture).Replace(',', ' ')).Append("</td></tr>");
                sb.Append("</table>");
            }
        }

        var query = $"kind={r.Kind.Slug()}&f={r.Sha256}{(opts.DeleteMissing ? "&del=1" : "")}";
        sb.Append("<div class=\"actions\">");
        if (!committed && r.CanCommit)
        {
            sb.Append("<form method=\"post\" action=\"/exchange/commit\"><input type=\"hidden\" name=\"kind\" value=\"").Append(r.Kind.Slug())
              .Append("\"><input type=\"hidden\" name=\"f\" value=\"").Append(r.Sha256).Append("\">");
            if (opts.DeleteMissing) sb.Append("<input type=\"hidden\" name=\"del\" value=\"1\">");
            sb.Append("<button type=\"submit\">").Append(T("xl.preview.commit")).Append("</button></form>");
        }
        if (r.TotalErrors > 0) sb.Append("<a class=\"btn ghost\" href=\"/exchange/marked?").Append(E(query)).Append("\">").Append(T("xl.preview.marked")).Append("</a>");
        sb.Append("<a class=\"btn ghost\" href=\"/exchange\">").Append(T("xl.preview.cancel")).Append("</a></div>");
        if (!committed && !r.CanCommit && !r.AlreadyLoaded) sb.Append(Notice(PanelText.Get("xl.preview.no_rows", lang), true));

        if (r.TotalErrors > 0)
        {
            sb.Append("<h2>").Append(F("xl.preview.errors", r.TotalErrors)).Append("</h2><table class=\"grid\"><tr><th class=\"num\">")
              .Append(T("xl.col.row")).Append("</th><th>").Append(T("xl.col.error")).Append("</th></tr>");
            foreach (var e in r.Errors.Take(ShownErrors))
                sb.Append("<tr><td class=\"num\">").Append(e.Row).Append("</td><td>").Append(E(e.Text(lang))).Append("</td></tr>");
            sb.Append("</table>");
            if (r.TotalErrors > ShownErrors) sb.Append("<p class=\"small\">").Append(F("xl.preview.more", ShownErrors)).Append("</p>");
        }
        sb.Append("<p class=\"small\">").Append(F("xl.preview.time", (r.ReadMs + r.ApplyMs) / 1000.0)).Append("</p>");
        return sb.ToString();
    }

    private static async Task<string> TasksBodyAsync(NpgsqlDataSource ds, string lang, CancellationToken ct)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            select t.id, t.number, t.kind, t.doc_date, w.name, t.status, l.lines, l.plan, l.fact,
                   (select max(e.at) from export_log e where e.task_id = t.id and e.kind = 'task_result')
            from task t
            left join warehouse w on w.id = t.warehouse_id
            left join lateral (
                select count(*)::int as lines, sum(x.plan) as plan, sum(x.fact) as fact from task_line x where x.task_id = t.id) l on true
            order by t.id desc
            limit $1
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = ShownTasks });
        var sb = new StringBuilder();
        var n = 0;
        await using (var r = await cmd.ExecuteReaderAsync(ct))
        {
            while (await r.ReadAsync(ct))
            {
                if (n++ == 0)
                {
                    sb.Append("<table class=\"grid\"><tr><th>").Append(T("tasks.col.number")).Append("</th><th>").Append(T("tasks.col.kind"))
                      .Append("</th><th>").Append(T("tasks.col.date")).Append("</th><th>").Append(T("tasks.col.warehouse")).Append("</th><th>")
                      .Append(T("tasks.col.status")).Append("</th><th class=\"num\">").Append(T("tasks.col.lines")).Append("</th><th class=\"num\">")
                      .Append(T("tasks.col.plan")).Append("</th><th class=\"num\">").Append(T("tasks.col.fact")).Append("</th><th>")
                      .Append(T("tasks.col.exported")).Append("</th><th></th></tr>");
                }
                var id = r.GetInt64(0);
                sb.Append("<tr><td><a href=\"/tasks/").Append(id).Append("\">").Append(E(r.GetString(1))).Append("</a></td><td>").Append(E(ExchangeText.Get("kind." + r.GetString(2), lang)))
                  .Append("</td><td>").Append(r.IsDBNull(3) ? "" : r.GetFieldValue<DateOnly>(3).ToString("dd.MM.yyyy", CultureInfo.InvariantCulture))
                  .Append("</td><td>").Append(E(r.IsDBNull(4) ? "" : r.GetString(4))).Append("</td><td>")
                  .Append(E(ExchangeText.Get("status." + r.GetString(5), lang))).Append("</td><td class=\"num\">").Append(r.GetInt32(6))
                  .Append("</td><td class=\"num\">").Append(Num(r, 7)).Append("</td><td class=\"num\">").Append(Num(r, 8)).Append("</td><td>")
                  .Append(r.IsDBNull(9) ? "" : Local(new DateTimeOffset(r.GetDateTime(9), TimeSpan.Zero)))
                  .Append("</td><td><a href=\"/tasks/").Append(id).Append("/result\">").Append(T("tasks.download")).Append("</a></td></tr>");
            }
        }
        if (n == 0) return Notice(PanelText.Get("tasks.empty", lang), false);
        sb.Append("</table>");
        if (n == ShownTasks) sb.Append("<p class=\"small\">").Append(E(PanelText.Format("tasks.shown", lang, ShownTasks))).Append("</p>");
        return sb.ToString();
    }

    /// <summary>
    /// «Показывать план на ТСД» для задания: true/false — своё значение в task.settings, null — по настройке панели.
    /// Версия задания растёт, если итоговое значение изменилось: ТСД перечитает задание.
    /// </summary>
    public static async Task SetShowPlanAsync(NpgsqlDataSource ds, long id, bool? value, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand($$"""
            with d as (select {{Signa.Service.Api.TaskApi.ShowPlanDefaultSql}} as v),
            u as (
                update task t set
                    settings = case when $2::boolean is null then t.settings - 'show_plan' else t.settings || jsonb_build_object('show_plan', $2::boolean) end,
                    version = t.version + case when coalesce((t.settings->>'show_plan')::boolean, (select v from d))
                                                    is distinct from coalesce($2::boolean, (select v from d)) then 1 else 0 end
                where t.id = $1 and t.kind = 'inventory'
                returning t.id)
            insert into audit_log (actor, action, details)
            select 'panel', 'task.show_plan', jsonb_build_object('task', u.id, 'value', $2::boolean) from u
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = id });
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)value ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Boolean });
        await cmd.ExecuteNonQueryAsync(ct);
    }

    private const int ShownLines = 2000;
    private const int ShownHistory = 200;

    /// <summary>Число подтверждённых на ТСД строк расхождений в записи task.finish.</summary>
    private static int ConfirmedCount(string? details)
    {
        if (details == null) return 0;
        using var d = System.Text.Json.JsonDocument.Parse(details);
        return d.RootElement.TryGetProperty("confirmed", out var c) && c.ValueKind == System.Text.Json.JsonValueKind.Array ? c.GetArrayLength() : 0;
    }

    private static async Task<string> TaskCardAsync(NpgsqlDataSource ds, long id, string lang, bool saved, CancellationToken ct)
    {
        string T(string k) => E(PanelText.Get(k, lang));
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var b = new NpgsqlBatch(c);
        var h = new NpgsqlBatchCommand($$"""
            select t.number, t.kind, t.doc_date, w.name, t.status, t.version, (t.settings->>'show_plan')::boolean, {{Signa.Service.Api.TaskApi.ShowPlanDefaultSql}},
                   (select o.error_text from outbox o where o.task_id = t.id and o.state = 'error' limit 1),
                   t.counterparty, t.finish_comment, t.multi_executor,
                   (select string_agg(d.name || coalesce(' / ' || u.name, ''), ', ' order by e.id) from task_executor e
                    join device d on d.id = e.device_id left join app_user u on u.id = e.user_id where e.task_id = t.id and e.released_at is null)
            from task t left join warehouse w on w.id = t.warehouse_id where t.id = $1
            """);
        h.Parameters.Add(new NpgsqlParameter { Value = id });
        b.BatchCommands.Add(h);
        var l = new NpgsqlBatchCommand("""
            select l.line_no, i.code, i.name, p.name, l.plan, l.fact, l.removed
            from task_line l join item i on i.id = l.item_id left join package p on p.id = l.package_id
            where l.task_id = $1 order by l.line_no limit $2
            """);
        l.Parameters.Add(new NpgsqlParameter { Value = id });
        l.Parameters.Add(new NpgsqlParameter { Value = ShownLines });
        b.BatchCommands.Add(l);
        // История: правки строк с ТСД (set_qty / reset_line — кто, когда, с какого ТСД) и завершение (audit_log).
        var hist = new NpgsqlBatchCommand("""
            select * from (
                select e.received_at as at, coalesce(e.device_time, e.received_at) as t, e.kind, l.line_no, i.name as item, e.qty,
                       u.name as usr, d.name as dev, e.reject->>'code' as rej, e.undone, null::jsonb as details
                from scan_event e join device d on d.id = e.device_id left join app_user u on u.id = e.user_id
                left join task_line l on l.id = e.line_id left join item i on i.id = e.item_id
                where e.task_id = $1 and e.kind in ('set_qty', 'reset_line')
                union all
                select a.at, a.at, case a.action when 'task.finish' then 'finish' else 'summary' end, null, null, null, u.name, d.name, null, false, a.details
                from audit_log a left join app_user u on u.id = a.user_id left join device d on d.id = (a.details->>'device')::bigint
                where a.action in ('task.finish', 'task.summary') and (a.details->>'task')::bigint = $1
            ) h order by at desc limit $2
            """);
        hist.Parameters.Add(new NpgsqlParameter { Value = id });
        hist.Parameters.Add(new NpgsqlParameter { Value = ShownHistory });
        b.BatchCommands.Add(hist);
        await using var r = await b.ExecuteReaderAsync(ct);
        if (!await r.ReadAsync(ct)) return Notice(PanelText.Get("tasks.not_found", lang), true);
        var sb = new StringBuilder();
        if (saved) sb.Append("<p class=\"note good\">").Append(T("set.tz.saved")).Append("</p>");
        var kind = r.GetString(1);
        sb.Append("<h2>").Append(E(r.GetString(0))).Append("</h2><p>").Append(E(ExchangeText.Get("kind." + kind, lang)));
        if (!r.IsDBNull(2)) sb.Append(" · ").Append(r.GetFieldValue<DateOnly>(2).ToString("dd.MM.yyyy", CultureInfo.InvariantCulture));
        if (!r.IsDBNull(3)) sb.Append(" · ").Append(E(r.GetString(3)));
        if (!r.IsDBNull(9)) sb.Append(" · ").Append(E(r.GetString(9)));
        sb.Append(" · ").Append(E(ExchangeText.Get("status." + r.GetString(4), lang))).Append("</p>");
        if (!r.IsDBNull(10)) sb.Append("<p>").Append(E(PanelText.Format("tasks.comment", lang, r.GetString(10)))).Append("</p>");
        if (!r.IsDBNull(12) && !r.GetBoolean(11) && kind != "collect")
            sb.Append("<form method=\"post\" action=\"/tasks/").Append(id).Append("/release\" class=\"card\"><p>")
              .Append(E(PanelText.Format("tasks.taken", lang, r.GetString(12)))).Append("</p><p class=\"small\">").Append(T("tasks.release.hint"))
              .Append("</p><p><button type=\"submit\" class=\"btn ghost\">").Append(T("tasks.release")).Append("</button></p></form>");
        if (!r.IsDBNull(8)) sb.Append(Notice(PanelText.Format("onec.task.error", lang, r.GetString(8)), true));
        if (kind == "inventory")
        {
            bool? own = r.IsDBNull(6) ? null : r.GetBoolean(6);
            var def = r.GetBoolean(7);
            string Opt(string v, string text, bool sel) => $"<option value=\"{v}\"{(sel ? " selected" : "")}>{E(text)}</option>";
            sb.Append("<form method=\"post\" action=\"/tasks/").Append(id).Append("/show_plan\" class=\"card\"><label class=\"field\">")
              .Append(T("tasks.show_plan")).Append("<select name=\"show_plan\">")
              .Append(Opt("", PanelText.Format("tasks.show_plan.default", lang, PanelText.Get(def ? "tasks.show_plan.yes" : "tasks.show_plan.no", lang)), own == null))
              .Append(Opt("1", PanelText.Get("tasks.show_plan.yes", lang), own == true))
              .Append(Opt("0", PanelText.Get("tasks.show_plan.no", lang), own == false))
              .Append("</select></label><p class=\"small\">").Append(T("tasks.show_plan.hint")).Append("</p><p><button type=\"submit\">")
              .Append(T("set.tz.save")).Append("</button></p></form>");
        }
        await r.NextResultAsync(ct);
        var n = 0;
        while (await r.ReadAsync(ct))
        {
            if (n++ == 0)
                sb.Append("<table class=\"grid\"><tr><th class=\"num\">№</th><th>").Append(T("tasks.col.code")).Append("</th><th>")
                  .Append(T("tasks.col.item")).Append("</th><th>").Append(T("tasks.col.package")).Append("</th><th class=\"num\">")
                  .Append(T("tasks.col.plan")).Append("</th><th class=\"num\">").Append(T("tasks.col.fact")).Append("</th></tr>");
            sb.Append("<tr").Append(r.GetBoolean(6) ? " class=\"off\"" : "").Append("><td class=\"num\">").Append(r.GetInt32(0)).Append("</td><td>")
              .Append(E(r.GetString(1))).Append("</td><td>").Append(E(r.GetString(2))).Append("</td><td>").Append(E(r.IsDBNull(3) ? "" : r.GetString(3)))
              .Append("</td><td class=\"num\">").Append(Num(r, 4)).Append("</td><td class=\"num\">").Append(Num(r, 5)).Append("</td></tr>");
        }
        if (n > 0) sb.Append("</table>");
        if (n == ShownLines) sb.Append("<p class=\"small\">").Append(E(PanelText.Format("tasks.shown", lang, ShownLines))).Append("</p>");
        await r.NextResultAsync(ct);
        var hn = 0;
        while (await r.ReadAsync(ct))
        {
            if (hn++ == 0)
                sb.Append("<h2>").Append(T("tasks.history")).Append("</h2><table class=\"grid\"><tr><th>").Append(T("tasks.history.time"))
                  .Append("</th><th>").Append(T("tasks.history.action")).Append("</th><th class=\"num\">№</th><th>").Append(T("tasks.col.item"))
                  .Append("</th><th class=\"num\">").Append(T("tasks.history.qty")).Append("</th><th>").Append(T("tasks.history.user"))
                  .Append("</th><th>").Append(T("tasks.history.device")).Append("</th></tr>");
            var kindH = r.GetString(2);
            var action = kindH switch
            {
                "set_qty" => T("tasks.history.set_qty"),
                "reset_line" => T("tasks.history.reset_line"),
                "summary" => T("tasks.history.summary"),
                _ => E(PanelText.Format("tasks.history.finish", lang, ConfirmedCount(r.IsDBNull(10) ? null : r.GetString(10)))),
            };
            if (!r.IsDBNull(8)) action += $" <span class=\"bad\">{E(PanelText.Format("tasks.history.rejected", lang, r.GetString(8)))}</span>";
            else if (r.GetBoolean(9)) action += $" <span class=\"small\">{T("tasks.history.undone")}</span>";
            sb.Append("<tr><td>").Append(E(PanelTime.Format(r.GetDateTime(1)))).Append("</td><td>").Append(action).Append("</td><td class=\"num\">")
              .Append(r.IsDBNull(3) ? "" : r.GetInt32(3).ToString(CultureInfo.InvariantCulture)).Append("</td><td>").Append(E(r.IsDBNull(4) ? "" : r.GetString(4)))
              .Append("</td><td class=\"num\">").Append(kindH is "finish" or "summary" ? "" : Num(r, 5)).Append("</td><td>").Append(E(r.IsDBNull(6) ? "—" : r.GetString(6)))
              .Append("</td><td>").Append(E(r.IsDBNull(7) ? "" : r.GetString(7))).Append("</td></tr>");
        }
        if (hn > 0) sb.Append("</table>");
        sb.Append("<p><a class=\"btn ghost\" href=\"/tasks/").Append(id).Append("/result\">").Append(T("tasks.download"))
          .Append("</a> <a class=\"btn ghost\" href=\"/tasks\">").Append(T("dev.back")).Append("</a></p>");
        return sb.ToString();
    }

    private static string Num(NpgsqlDataReader r, int i) =>
        r.IsDBNull(i) ? "" : r.GetDecimal(i).ToString("0.###", CultureInfo.InvariantCulture);
}
