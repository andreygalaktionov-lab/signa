using Signa.Emulator;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>
/// Заготовки к отгрузке (этап 6, docs/test-scenarios.md, раздел В): правила записаны до кода. Начиная этап, убрать Skip и
/// добавить shipment в OneCApi.Kinds. Код отказа over_forbidden — предложение, его ещё нет в службе.
/// </summary>
[Collection(ServiceCollection.Name)]
public sealed class ShipmentTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private const string Later = "Отгрузка — этап 6: правила записаны заранее";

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

    [Fact(Skip = Later)]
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

    [Fact(Skip = Later)]
    public async Task Item_outside_the_order_is_rejected()
    {
        var s = await OrderAsync(1);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        emu.Scan(s.Task, s.OtherEan);
        Assert.Equal(["foreign_forbidden"], (await emu.FlushAsync()).SelectMany(r => r.Json.RejectedCodes()));
        Assert.Equal(1, await f.ScalarAsync<long>("select count(*) from task_line where task_id = @Id", new { s.Id }));
    }

    [Fact(Skip = Later)]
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

    [Fact(Skip = Later)]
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

    [Fact(Skip = Later)]
    public async Task One_order_has_one_picker()
    {
        var s = await OrderAsync(5);
        using var first = await f.PairedAsync();
        using var second = await f.PairedAsync();
        Assert.True((await first.TakeAsync(s.Task)).Ok);
        Assert.False((await second.TakeAsync(s.Task)).Ok);
    }
}
