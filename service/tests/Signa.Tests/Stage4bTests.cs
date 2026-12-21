using System.Net;
using System.Text.Json;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>
/// Этап 4b: настройки операции «Инвентаризация» в панели (ручная правка количества, недобор, товар не из задания) —
/// хранение, доставка на ТСД через sync base, проверка службой; обнуление строки любым пользователем; правка строки по
/// товару; сводка расхождений; завершение по настройке «Недобор»; история правок на странице задания.
/// Тесты класса делят базу, поэтому каждый, кто меняет настройки, ставит нужные значения сам.
/// </summary>
[Collection(ServiceCollection.Name)]
public sealed class Stage4bTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private Task<HttpResponseMessage> SaveOp(string manualQty, string shortage, string foreign, string kind = "inventory") =>
        f.Panel.PostAsync(f.PanelUrl("/settings/op"), new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["kind"] = kind, ["manual_qty"] = manualQty, ["shortage"] = shortage, ["foreign"] = foreign,
        }));

    [Fact]
    public void Defaults_and_permissions()
    {
        // Инвентаризация: правка — старший, недобор разрешён (решение владельца), товар не из задания — с предупреждением.
        Assert.Equal(new OpSettings("senior", "allow", "warn"), OpSettings.Defaults("inventory"));
        Assert.False(OpSettings.CanSetQty("senior", "picker"));
        Assert.True(OpSettings.CanSetQty("senior", "senior") && OpSettings.CanSetQty("senior", "admin"));
        Assert.True(OpSettings.CanSetQty("all", "picker") && OpSettings.CanSetQty("all", null));
        Assert.False(OpSettings.CanSetQty("forbid", "admin"));
        Assert.False(OpSettings.CanSetQty("unknown", "admin"));

        // Строки setting: неизвестное значение или испорченный JSON — по умолчанию; другая операция отдельно.
        var map = OpSettings.FromRows([
            ("manual_qty", "op:inventory", "\"all\""), ("shortage", "op:inventory", "\"senior\""), ("foreign", "op:inventory", "nope"),
            ("shortage", "op:receipt", "\"forbid\""),
        ]);
        Assert.Equal(new OpSettings("all", "allow", "warn"), map["inventory"]);
        Assert.Equal("forbid", map["receipt"].Shortage);
        Assert.Equal("forbid", map["shipment"].Foreign);
    }

    [Fact]
    public void Discrepancies_are_counted_per_item_in_base_units()
    {
        // Товар 1: строка в штуках (план 10, факт 4) + строка коробами × 12 (план 1, факт 1) → план 22, факт 16 — недостача.
        // Товар 2: план 5, факт 7 — излишек. Товар 3: план 3, факт 3. Товар 4: добавлен сканом, факт 2 — не из задания.
        // Товар 5: добавлен, факт 0 (скан отменён) — не показывается. Товар 6: строка документа без плана — не расхождение.
        var (lines, total) = Discrepancies.Classify([
            (1, 1, 10m, 4m, false, 1m), (2, 1, 1m, 1m, false, 12m), (3, 2, 5m, 7m, false, 1m), (4, 3, 3m, 3m, false, 1m),
            (5, 4, null, 2m, true, 1m), (6, 5, null, 0m, true, 1m), (7, 6, null, 9m, false, 1m),
        ]);
        Assert.Equal(4, total);
        Assert.Equal(3, lines.Count);
        var a = lines.Single(l => l.Item == 1);
        Assert.Equal(("shortage", 22m, 16m), (a.Kind, a.Plan!.Value, a.Fact));
        Assert.Equal([1L, 2L], a.Lines);
        Assert.Equal("surplus", lines.Single(l => l.Item == 2).Kind);
        Assert.Equal(("foreign", (decimal?)null, 2m), (lines.Single(l => l.Item == 4).Kind, lines.Single(l => l.Item == 4).Plan, lines.Single(l => l.Item == 4).Fact));
        Assert.Null(Discrepancies.Blocked(new OpSettings("senior", "allow", "warn"), lines));
        Assert.Equal("err.shortage_forbidden", Discrepancies.Blocked(new OpSettings("senior", "forbid", "warn"), lines));
        Assert.Null(Discrepancies.Blocked(new OpSettings("senior", "forbid", "warn"), lines.Where(l => l.Kind != "shortage").ToList()));
    }

    [Fact]
    public async Task Panel_settings_are_saved_audited_and_reach_tsd()
    {
        using var emu = await f.PairedAsync();
        await emu.SyncAsync();
        var s = await f.SeedAsync();

        var page = await (await f.Panel.GetAsync(f.PanelUrl("/settings"))).Content.ReadAsStringAsync();
        Assert.Contains("Ручная правка количества", page);
        Assert.Contains("value=\"senior\" selected", page);
        Assert.Contains("value=\"allow\" selected", page);
        Assert.Contains("value=\"warn\" selected", page);
        var en = await (await f.Panel.GetAsync(f.PanelUrl("/settings?lang=en"))).Content.ReadAsStringAsync();
        Assert.Contains("Block finishing", en);

        Assert.Equal(HttpStatusCode.OK, (await SaveOp("all", "forbid", "forbid")).StatusCode);
        try
        {
            var pages = await emu.SyncAsync();
            var settings = pages.SelectMany(p => p.TryGetProperty("settings", out var a) ? a.EnumerateArray() : Enumerable.Empty<JsonElement>())
                .Where(x => x.GetProperty("scope").GetString() == "op:inventory")
                .ToDictionary(x => x.GetProperty("key").GetString()!, x => x.GetProperty("value").GetString());
            Assert.Equal("all", settings["manual_qty"]);
            Assert.Equal("forbid", settings["shortage"]);
            Assert.Equal("forbid", settings["foreign"]);

            var take = (await emu.TakeAsync(s.Task)).Json.GetProperty("settings");
            Assert.Equal("all", take.GetProperty("manual_qty").GetString());
            Assert.Equal("forbid", take.GetProperty("shortage").GetString());
            Assert.Equal("forbid", take.GetProperty("foreign").GetString());
            Assert.False(take.GetProperty("show_plan").GetBoolean());

            Assert.True(await f.ScalarAsync<long>("select count(*) from audit_log where action = 'setting.op'") >= 3);
            // Неизвестное значение и операция, которой нет в панели, не сохраняются.
            var bad = await (await SaveOp("everyone", "allow", "warn")).Content.ReadAsStringAsync();
            Assert.Contains("не сохранено", bad);
            Assert.Equal("\"all\"", await f.ScalarAsync<string>("select value::text from setting where key = 'manual_qty' and scope = 'op:inventory'"));
            Assert.False(await OpSettings.SaveAsync(f.Ds, "shipment", "shortage", "allow", default));
            Assert.Equal(0L, await f.ScalarAsync<long>("select count(*) from setting where scope = 'op:shipment'"));
        }
        finally
        {
            await SaveOp("senior", "allow", "warn");
        }
    }

    [Fact]
    public async Task Manual_qty_setting_is_enforced_by_role()
    {
        var s = await f.SeedAsync();
        var picker = await f.UserAsync("picker");
        var senior = await f.UserAsync("senior");
        var admin = await f.UserAsync("admin");
        using var emu = await f.PairedAsync();
        try
        {
            await SaveOp("forbid", "allow", "warn");
            emu.SetQty(s.Task, s.LineA, 3, admin);
            var r = (await emu.FlushAsync()).Single().Json;
            Assert.Equal(["forbidden"], r.RejectedCodes());
            Assert.Equal("err.manual_qty_forbidden", r.GetProperty("rejected")[0].GetProperty("message_key").GetString());
            emu.ResetLine(s.Task, s.LineA, picker); // обнулить можно при любой настройке
            Assert.Empty((await emu.FlushAsync()).Single().Json.RejectedCodes());

            await SaveOp("senior", "allow", "warn");
            emu.SetQty(s.Task, s.LineA, 4, picker);
            emu.SetQty(s.Task, s.LineA, 5, null); // без пользователя — роли нет
            emu.SetQty(s.Task, s.LineA, 6, admin);
            r = (await emu.FlushAsync()).Single().Json;
            Assert.Equal(["forbidden", "forbidden"], r.RejectedCodes());
            Assert.Equal(6m, r.FactOf(s.LineA));

            await SaveOp("all", "allow", "warn");
            emu.SetQty(s.Task, s.LineA, 2, picker);
            r = (await emu.FlushAsync()).Single().Json;
            Assert.Empty(r.RejectedCodes());
            Assert.Equal(2m, r.FactOf(s.LineA));
            _ = senior;
        }
        finally
        {
            await SaveOp("senior", "allow", "warn");
        }
    }

    [Fact]
    public async Task Foreign_item_setting_and_edit_by_item()
    {
        var s = await f.SeedAsync();
        var senior = await f.UserAsync("senior");
        var picker = await f.UserAsync("picker");
        using var emu = await f.PairedAsync();
        try
        {
            // С предупреждением: скан товара не из задания добавляет строку; правка по товару в той же пачке — на неё.
            emu.Scan(s.Task, s.EanC, user: picker);
            emu.SetQtyByItem(s.Task, s.ItemC, 4, senior);
            emu.Scan(s.Task, s.EanC, user: picker);
            var r = (await emu.FlushAsync()).Single().Json;
            Assert.Empty(r.RejectedCodes());
            var lineC = await f.ScalarAsync<long>("select id from task_line where task_id = @t and item_id = @i", new { t = s.TaskId, i = s.ItemC });
            Assert.Equal(5m, r.FactOf(lineC));
            Assert.Null(await f.ScalarAsync<string?>("select ext_line_id from task_line where id = @l", new { l = lineC }));
            var take = (await emu.TakeAsync(s.Task)).Json;
            Assert.True(take.GetProperty("lines").EnumerateArray().Single(l => l.GetProperty("id").GetInt64() == lineC).GetProperty("added").GetBoolean());
            Assert.False(take.GetProperty("lines").EnumerateArray().Single(l => l.GetProperty("id").GetInt64() == s.LineA).TryGetProperty("added", out _));

            emu.ResetItem(s.Task, s.ItemC, picker);
            Assert.Equal(0m, (await emu.FlushAsync()).Single().Json.FactOf(lineC));

            // Запретить: новый товар не из задания не принимается ни сканом, ни правкой; уже добавленная строка — правится.
            await SaveOp("senior", "allow", "forbid");
            var itemD = await f.ScalarAsync<long>("insert into item (code, name, search_text) values (@c, 'Кофе', lower(@c)) returning id", new { c = "D-" + Guid.NewGuid().ToString("N")[..8] });
            var eanD = ApiFixture.NextEan();
            await f.ScalarAsync<int>("insert into barcode (value, item_id, source) values (@v, @i, 'excel') returning 1", new { v = eanD, i = itemD });
            emu.Scan(s.Task, eanD, user: picker);
            emu.SetQtyByItem(s.Task, itemD, 1, senior);
            emu.SetQtyByItem(s.Task, s.ItemC, 2, senior);
            r = (await emu.FlushAsync()).Single().Json;
            Assert.Equal(["foreign_forbidden", "foreign_forbidden"], r.RejectedCodes());
            Assert.Equal(2m, r.FactOf(lineC));
            Assert.Equal(0L, await f.ScalarAsync<long>("select count(*) from task_line where task_id = @t and item_id = @i", new { t = s.TaskId, i = itemD }));
        }
        finally
        {
            await SaveOp("senior", "allow", "warn");
        }
    }

    [Fact]
    public async Task Summary_and_finish_follow_shortage_setting_and_history_is_shown()
    {
        var s = await f.SeedAsync();
        var senior = await f.UserAsync("senior");
        var picker = await f.UserAsync("picker");
        using var emu = await f.PairedAsync();
        try
        {
            await SaveOp("senior", "forbid", "warn");
            Assert.True((await emu.TakeAsync(s.Task, picker)).Ok);
            for (var i = 0; i < 12; i++) emu.Scan(s.Task, s.EanA, user: picker); // план 10 → излишек
            emu.Scan(s.Task, s.EanC, user: picker); // не из задания
            emu.Scan(s.Task, ApiFixture.Marking(s, "SN1"), "datamatrix", user: picker); // B: план 5, факт 1 → недостача
            Assert.Empty((await emu.FlushAsync()).Single().Json.RejectedCodes());

            // Сводка: план отдаётся и при слепом пересчёте (show_plan = false) — ТСД просит её только после «Завершить».
            var sum = (await emu.DiscrepanciesAsync(s.Task, picker)).Json;
            Assert.Equal("forbid", sum.GetProperty("shortage").GetString());
            Assert.Equal("err.shortage_forbidden", sum.GetProperty("blocked").GetString());
            Assert.Equal(2, sum.GetProperty("total").GetInt32());
            Assert.Equal(0, sum.GetProperty("matched").GetInt32());
            var byKind = sum.GetProperty("lines").EnumerateArray().ToDictionary(l => l.GetProperty("kind").GetString()!);
            Assert.Equal(5m, byKind["shortage"].Dec("plan"));
            Assert.Equal(1m, byKind["shortage"].Dec("fact"));
            Assert.Equal(12m, byKind["surplus"].Dec("fact"));
            Assert.Equal(s.ItemC, byKind["foreign"].GetProperty("item").GetInt64());
            Assert.False(byKind["foreign"].TryGetProperty("plan", out _));

            // Недобор запрещён — завершение отклонено, задание открыто.
            var fin = await emu.FinishAsync(s.Task, Guid.NewGuid(), [s.LineA, s.LineB], user: picker);
            Assert.Equal(409, fin.Status);
            Assert.Equal("shortage_forbidden", fin.ErrorCode);
            Assert.Equal("err.shortage_forbidden", fin.Json.GetProperty("error").GetProperty("message_key").GetString());
            Assert.Equal("1", fin.Json.GetProperty("error").GetProperty("args").GetProperty("lines").GetString());
            Assert.Equal("in_progress", await f.ScalarAsync<string>("select status from task where id = @t", new { t = s.TaskId }));

            // Старший задаёт количество B = 5 → недостачи нет, завершение проходит; подтверждённые строки сохраняются.
            emu.SetQty(s.Task, s.LineB, 5, senior);
            Assert.Empty((await emu.FlushAsync()).Single().Json.RejectedCodes());
            sum = (await emu.DiscrepanciesAsync(s.Task)).Json;
            Assert.False(sum.TryGetProperty("blocked", out _));
            var lineC = await f.ScalarAsync<long>("select id from task_line where task_id = @t and item_id = @i", new { t = s.TaskId, i = s.ItemC });
            var finishUuid = Guid.NewGuid();
            fin = await emu.FinishAsync(s.Task, finishUuid, [s.LineA, lineC], user: picker);
            Assert.True(fin.Ok, fin.Json.ToString());
            Assert.Equal(2L, await f.ScalarAsync<long>("select count(*) from task_line where task_id = @t and confirmed_at is not null", new { t = s.TaskId }));
            Assert.Equal(1L, await f.ScalarAsync<long>(
                "select count(*) from audit_log where action = 'task.finish' and (details->>'task')::bigint = @t and (details->>'surplus')::int = 1 and (details->>'foreign')::int = 1",
                new { t = s.TaskId }));
            // Повтор того же finish — тот же ответ (настройка уже не проверяется), второй записи в журнале нет.
            Assert.True((await emu.FinishAsync(s.Task, finishUuid, [s.LineA, lineC], user: picker)).Ok);
            Assert.Equal(1L, await f.ScalarAsync<long>("select count(*) from audit_log where action = 'task.finish' and (details->>'task')::bigint = @t", new { t = s.TaskId }));

            // История на странице задания: правка — кто и с какого ТСД; завершение с числом подтверждённых строк.
            var card = await (await f.Panel.GetAsync(f.PanelUrl($"/tasks/{s.TaskId}"))).Content.ReadAsStringAsync();
            Assert.Contains("История правок", card);
            Assert.Contains("Задано количество", card);
            Assert.Contains("Кладовщик senior", card);
            Assert.Contains(emu.Name!, card);
            Assert.Contains("подтверждено строк расхождений: 2", card);
            Assert.Contains("Показана сводка расхождений с планом", card);
            Assert.Equal(1L, await f.ScalarAsync<long>(
                "select count(*) from audit_log a join app_user u on u.id = a.user_id where a.action = 'task.summary' and (a.details->>'task')::bigint = @t and u.uuid = @p",
                new { t = s.TaskId, p = picker }));
        }
        finally
        {
            await SaveOp("senior", "allow", "warn");
        }
    }

    [Fact]
    public async Task Finish_with_shortage_is_allowed_by_default()
    {
        var s = await f.SeedAsync();
        using var emu = await f.PairedAsync();
        emu.Scan(s.Task, s.EanA);
        await emu.FlushAsync();
        var sum = (await emu.DiscrepanciesAsync(s.Task)).Json;
        Assert.Equal("allow", sum.GetProperty("shortage").GetString());
        Assert.Equal(2, sum.GetProperty("lines").GetArrayLength());
        // Старый клиент (пустой список подтверждений) тоже проходит.
        var fin = await emu.FinishAsync(s.Task, Guid.NewGuid());
        Assert.True(fin.Ok);
        Assert.Equal(404, (await emu.DiscrepanciesAsync(Guid.NewGuid())).Status);
    }
}
