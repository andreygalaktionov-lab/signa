using Signa.Emulator;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>
/// Отгрузка (ADR-0013, docs/test-scenarios.md, раздел В). Тесты класса делят базу: кто меняет настройки, возвращает простые.
/// </summary>
[Collection(ServiceCollection.Name)]
public sealed class ShipmentTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private sealed record Shipment(Guid Task, long Id, string Item, string Ean, string Box, string OtherEan, string Ref);

    /// <summary>Заказ из 1С: один товар, план задан; короб — 12 штук; второй товар есть в справочнике, но не в заказе.</summary>
    private async Task<Shipment> OrderAsync(decimal plan)
    {
        var (item, other, doc) = (Guid.NewGuid().ToString(), Guid.NewGuid().ToString(), Guid.NewGuid().ToString());
        var (ean, box, otherEan) = (ApiFixture.NextEan(), ApiFixture.NextEan(), ApiFixture.NextEan());
        var catalog = await OneCApi.CatalogAsync(f.Ds, new OneCCatalog(null, null,
        [
            new OneCItem(item, "1", null, "Сок", "шт", false, false, false, [new OneCPackage("box", "короб", 12)], [new OneCBarcode(ean, null), new OneCBarcode(box, "box")]),
            new OneCItem(other, "2", null, "Чай", "шт", false, false, false, [], [new OneCBarcode(otherEan, null)]),
        ]), default);
        Assert.Empty(catalog.Errors);
        await PlanAsync(doc, item, plan);
        return new Shipment(await f.ScalarAsync<Guid>("select uuid from task where ext_id = @doc", new { doc }),
            await f.ScalarAsync<long>("select id from task where ext_id = @doc", new { doc }), item, ean, box, otherEan, doc);
    }

    private async Task PlanAsync(string doc, string item, decimal plan)
    {
        await OneCApi.TasksAsync(f.Ds, new OneCTasks([new OneCTask(doc, "shipment", "ЗК-1", null, null, "ООО Клиент", null, null, false, [new OneCTaskLine(item, plan)])]), default);
        Assert.Equal(plan, await f.ScalarAsync<decimal>("select l.plan from task_line l join task t on t.id = l.task_id where t.ext_id = @doc", new { doc }));
    }

    private Task<decimal> FactAsync(Shipment s) => f.ScalarAsync<decimal>("select coalesce(sum(fact), 0) from task_line where task_id = @Id", new { s.Id });

    [Fact]
    public async Task Extra_scan_is_rejected_and_box_that_does_not_fit_is_rejected_whole()
    {
        var s = await OrderAsync(14);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        emu.Scan(s.Task, s.Box);
        emu.Scan(s.Task, s.Box); // 24 > 14
        emu.Scan(s.Task, s.Ean);
        emu.Scan(s.Task, s.Ean);
        emu.Scan(s.Task, s.Ean); // 15 > 14
        var replies = await emu.FlushAsync();
        Assert.Equal(["over_forbidden", "over_forbidden"], replies.SelectMany(r => r.Json.RejectedCodes()));
        Assert.Equal(14m, await FactAsync(s));
    }

    [Fact]
    public async Task Item_outside_the_order_is_rejected()
    {
        var s = await OrderAsync(1);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        emu.Scan(s.Task, s.OtherEan);
        Assert.Equal(["foreign_forbidden"], (await emu.FlushAsync()).SelectMany(r => r.Json.RejectedCodes()));
        Assert.Equal(1, await f.ScalarAsync<long>("select count(*) from task_line where task_id = @Id", new { s.Id }));
    }

    [Fact]
    public async Task Offline_picks_above_the_plan_never_exceed_it()
    {
        var s = await OrderAsync(10);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        for (var i = 0; i < 15; i++) emu.Scan(s.Task, s.Ean); // связи не было, отправлено одной пачкой
        Assert.Equal(5, (await emu.FlushAsync()).SelectMany(r => r.Json.RejectedCodes()).Count());
        await emu.FlushAsync(resend: true);
        Assert.Equal(10m, await FactAsync(s));
    }

    [Fact]
    public async Task Order_reduced_below_the_picked_quantity_keeps_the_fact()
    {
        var s = await OrderAsync(5);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        for (var i = 0; i < 5; i++) emu.Scan(s.Task, s.Ean);
        await emu.FlushAsync();
        await PlanAsync(s.Ref, s.Item, 3);
        Assert.Equal(5m, await FactAsync(s));
    }

    [Fact]
    public async Task One_order_has_one_picker()
    {
        var s = await OrderAsync(5);
        using var first = await f.PairedAsync();
        using var second = await f.PairedAsync();
        Assert.True((await first.TakeAsync(s.Task)).Ok);
        Assert.False((await second.TakeAsync(s.Task)).Ok);
    }

    private static List<string> Codes(List<ApiReply> replies) => replies.SelectMany(r => r.Json.RejectedCodes()).ToList();

    [Fact]
    public async Task Two_devices_together_never_exceed_the_plan()
    {
        // Совместного отбора нет, но предел обязан устоять и при одновременной отправке (заказ сняли с первого ТСД).
        var s = await OrderAsync(10);
        using var a = await f.PairedAsync();
        using var b = await f.PairedAsync();
        for (var i = 0; i < 10; i++) { a.Scan(s.Task, s.Ean); b.Scan(s.Task, s.Ean); }
        var replies = await Task.WhenAll(a.FlushAsync(batchSize: 1), b.FlushAsync(batchSize: 1));
        Assert.Equal(10, replies.SelectMany(Codes).Count(x => x == "over_forbidden"));
        Assert.Equal(10m, await FactAsync(s));
    }

    [Fact]
    public async Task Edits_and_undo_respect_the_plan()
    {
        var s = await OrderAsync(10);
        var line = await f.ScalarAsync<long>("select id from task_line where task_id = @Id", new { s.Id });
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        for (var i = 0; i < 9; i++) emu.Scan(s.Task, s.Ean);
        emu.SetQty(s.Task, line, 11);                  // больше плана
        var reset = emu.ResetLine(s.Task, line, null);
        for (var i = 0; i < 8; i++) emu.Scan(s.Task, s.Ean);
        Assert.Equal(["over_forbidden"], Codes(await emu.FlushAsync()));
        Assert.Equal(8m, await FactAsync(s));

        emu.Undo(reset, s.Task);                       // вернуло бы 9 + 8 = 17
        Assert.Equal(["over_forbidden"], Codes(await emu.FlushAsync()));
        Assert.Equal(8m, await FactAsync(s));

        var last = emu.Scan(s.Task, s.Ean);
        emu.Undo(last, s.Task);
        emu.Scan(s.Task, s.Ean);
        emu.Scan(s.Task, s.Ean);
        emu.Scan(s.Task, s.Ean);                       // 11-й
        Assert.Equal(["over_forbidden"], Codes(await emu.FlushAsync()));
        Assert.Equal(10m, await FactAsync(s));
        emu.Undo(last, s.Task);                        // второй раз нельзя, факт тот же
        Assert.Equal(["undo_already"], Codes(await emu.FlushAsync()));
        Assert.Equal(10m, await FactAsync(s));
    }

    [Fact]
    public async Task Short_order_finishes_with_confirmation_and_comment_goes_to_1c()
    {
        var s = await OrderAsync(5);
        using var emu = await f.PairedAsync();
        var take = (await emu.TakeAsync(s.Task)).Json;
        Assert.True(take.GetProperty("settings").GetProperty("show_plan").GetBoolean());
        Assert.False(take.GetProperty("multi_executor").GetBoolean());
        emu.Scan(s.Task, s.Ean, qty: 3);
        Assert.Empty(Codes(await emu.FlushAsync()));
        var sum = (await emu.DiscrepanciesAsync(s.Task)).Json;
        Assert.Equal("shortage", Assert.Single(sum.GetProperty("lines").EnumerateArray()).GetProperty("kind").GetString());
        Assert.False(sum.TryGetProperty("blocked", out _));
        Assert.True((await emu.FinishAsync(s.Task, Guid.NewGuid(), comment: "  Нет на полке ")).Ok);
        var json = ApiJson.Write(await OneCApi.ResultAsync(f.Ds, await f.ScalarAsync<Guid>("select uuid from outbox where task_id = @Id and target = '1c'", new { s.Id }), default));
        Assert.Equal("Нет на полке", System.Text.Json.JsonDocument.Parse(json).RootElement.GetProperty("comment").GetString());
        var page = await (await f.Panel.GetAsync(f.PanelUrl($"/tasks/{s.Id}"))).Content.ReadAsStringAsync();
        Assert.Contains("Нет на полке", System.Net.WebUtility.HtmlDecode(page));
    }

    [Fact]
    public async Task Order_changed_in_1c_must_be_cleaned_up_before_finishing()
    {
        var s = await OrderAsync(5);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        emu.Scan(s.Task, s.Ean, qty: 5);
        await emu.FlushAsync();
        await PlanAsync(s.Ref, s.Item, 3);
        var fin = await emu.FinishAsync(s.Task, Guid.NewGuid());
        Assert.Equal((409, "over_forbidden"), (fin.Status, fin.ErrorCode));
        var line = await f.ScalarAsync<long>("select id from task_line where task_id = @Id", new { s.Id });
        emu.SetQty(s.Task, line, 4); // ещё больше плана, но меньше, чем было: положить обратно по одной можно
        emu.SetQty(s.Task, line, 3);
        Assert.Empty(Codes(await emu.FlushAsync()));

        // Строку убрали из заказа совсем: отобранное — «не из задания», добавлять нельзя, убрать можно.
        await OneCApi.TasksAsync(f.Ds, new OneCTasks([new OneCTask(s.Ref, "shipment", "ЗК-1", null, null, null, null, null, false, [])]), default);
        Assert.Equal("foreign", (await emu.DiscrepanciesAsync(s.Task)).Json.GetProperty("lines")[0].GetProperty("kind").GetString());
        emu.Scan(s.Task, s.Ean);
        Assert.Equal(["foreign_forbidden"], Codes(await emu.FlushAsync()));
        Assert.False((await emu.FinishAsync(s.Task, Guid.NewGuid())).Ok);
        emu.ResetLine(s.Task, line, null);
        Assert.Empty(Codes(await emu.FlushAsync()));
        Assert.True((await emu.FinishAsync(s.Task, Guid.NewGuid())).Ok);
    }

    [Fact]
    public async Task Broken_device_is_released_from_the_panel_and_its_late_scans_are_refused()
    {
        var s = await OrderAsync(5);
        using var first = await f.PairedAsync();
        using var second = await f.PairedAsync();
        await first.TakeAsync(s.Task);
        first.Scan(s.Task, s.Ean);
        Assert.Contains("/release", await (await f.Panel.GetAsync(f.PanelUrl($"/tasks/{s.Id}"))).Content.ReadAsStringAsync());
        await f.Panel.PostAsync(f.PanelUrl($"/tasks/{s.Id}/release"), new FormUrlEncodedContent([]));
        Assert.Equal("paused", await f.ScalarAsync<string>("select status from task where id = @Id", new { s.Id }));
        Assert.True((await second.TakeAsync(s.Task)).Ok);
        second.Scan(s.Task, s.Ean, qty: 5);
        Assert.Empty(Codes(await second.FlushAsync()));
        Assert.Equal(["task_taken"], Codes(await first.FlushAsync()));
        Assert.Equal("task_taken", (await first.FinishAsync(s.Task, Guid.NewGuid())).ErrorCode);
        Assert.Equal(5m, await FactAsync(s));
        Assert.True((await second.FinishAsync(s.Task, Guid.NewGuid())).Ok);
    }

    [Fact]
    public async Task Expert_settings_change_the_rules_and_simple_level_restores_them()
    {
        Task<HttpResponseMessage> Level(string v) => f.Panel.PostAsync(f.PanelUrl("/settings/level"), new FormUrlEncodedContent(new Dictionary<string, string> { ["level"] = v }));
        async Task<string> Page() => System.Net.WebUtility.HtmlDecode(await (await f.Panel.GetAsync(f.PanelUrl("/settings"))).Content.ReadAsStringAsync());
        var s = await OrderAsync(2);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        try
        {
            Assert.DoesNotContain("Перебор (больше", await Page());
            await Level("expert");
            var page = await Page();
            Assert.Contains("Перебор (больше", page);
            Assert.Contains("Комментарий при завершении", page);
            var saved = await f.Panel.PostAsync(f.PanelUrl("/settings/op"), new FormUrlEncodedContent(new Dictionary<string, string>
                { ["kind"] = "shipment", ["over"] = "warn", ["shortage"] = "forbid", ["comment"] = "on", ["manual_qty"] = "all" }));
            Assert.Contains("value=\"on\" selected", await saved.Content.ReadAsStringAsync());

            emu.Scan(s.Task, s.Ean);
            await emu.FlushAsync();
            Assert.Equal("shortage_forbidden", (await emu.FinishAsync(s.Task, Guid.NewGuid())).ErrorCode);
            emu.Scan(s.Task, s.Box);
            Assert.Empty(Codes(await emu.FlushAsync())); // 13 > 2, но разрешено
            Assert.Equal(13m, await FactAsync(s));

            // Отличие от стандарта всегда видно, даже если уровень не переключали.
            await f.ScalarAsync<int>("with d as (delete from setting where key = 'op.expert' returning 1) select count(*)::int from d");
            Assert.Contains("Перебор (больше", await Page());
        }
        finally
        {
            await Level("simple");
        }
        Assert.DoesNotContain("Перебор (больше", await Page());
        await using (var c = await f.Ds.OpenConnectionAsync())
            Assert.Equal(OpSettings.Defaults("shipment"), await OpSettings.LoadAsync(c, null, "shipment", default));
        emu.Scan(s.Task, s.Ean);
        Assert.Equal(["over_forbidden"], Codes(await emu.FlushAsync()));
    }

    [Fact]
    public async Task Order_line_without_a_plan_is_refused()
    {
        var s = await OrderAsync(1);
        var r = await OneCApi.TasksAsync(f.Ds, new OneCTasks([new OneCTask(Guid.NewGuid().ToString(), "shipment", "ЗК-2", null, null, null, null, null, false, [new OneCTaskLine(s.Item, null)])]), default);
        Assert.Contains("bad_plan", ApiJson.Write(r));
    }
}
