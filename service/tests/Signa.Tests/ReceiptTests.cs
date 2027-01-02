using System.Text.Json;
using Signa.Emulator;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Приёмка (ADR-0014, docs/test-scenarios.md, раздел Г). Тесты класса делят базу: кто меняет настройки, возвращает простые.</summary>
[Collection(ServiceCollection.Name)]
public sealed class ReceiptTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private sealed record Receipt(Guid Task, long Id, string Ref, string Item, string Ean, string Box, string Other, string OtherEan);

    /// <summary>Поступление из 1С: один товар (короб — 12 штук); второй товар есть в справочнике, но не в документе.</summary>
    private async Task<Receipt> DocumentAsync(decimal plan)
    {
        var (item, other, doc) = (Guid.NewGuid().ToString(), Guid.NewGuid().ToString(), Guid.NewGuid().ToString());
        var (ean, box, otherEan) = (ApiFixture.NextEan(), ApiFixture.NextEan(), ApiFixture.NextEan());
        var catalog = await OneCApi.CatalogAsync(f.Ds, new OneCCatalog(null, null,
        [
            new OneCItem(item, "1", null, "Сок", "шт", false, false, false, [new OneCPackage("box", "короб", 12)], [new OneCBarcode(ean, null), new OneCBarcode(box, "box")]),
            new OneCItem(other, "2", null, "Чай", "шт", false, false, false, [], [new OneCBarcode(otherEan, null)]),
        ]), default);
        Assert.Empty(catalog.Errors);
        await SendAsync(doc, new OneCTaskLine(item, plan));
        return new Receipt(await f.ScalarAsync<Guid>("select uuid from task where ext_id = @doc", new { doc }),
            await f.ScalarAsync<long>("select id from task where ext_id = @doc", new { doc }), doc, item, ean, box, other, otherEan);
    }

    private async Task<string> SendAsync(string doc, params OneCTaskLine[] lines) => ApiJson.Write(await OneCApi.TasksAsync(f.Ds,
        new OneCTasks([new OneCTask(doc, "receipt", "ПТ-1", null, null, "ООО Поставщик", null, null, false, [.. lines])]), default));

    private Task<decimal> FactAsync(Receipt r) => f.ScalarAsync<decimal>("select coalesce(sum(fact), 0) from task_line where task_id = @Id", new { r.Id });
    private static List<string> Codes(List<ApiReply> replies) => replies.SelectMany(r => r.Json.RejectedCodes()).ToList();

    private Task<HttpResponseMessage> Level(string v) =>
        f.Panel.PostAsync(f.PanelUrl("/settings/level"), new FormUrlEncodedContent(new Dictionary<string, string> { ["level"] = v }));

    private async Task SaveOpAsync(string over, string foreign)
    {
        var page = await (await f.Panel.PostAsync(f.PanelUrl("/settings/op"), new FormUrlEncodedContent(new Dictionary<string, string>
            { ["kind"] = "receipt", ["over"] = over, ["foreign"] = foreign, ["shortage"] = "allow", ["comment"] = "off", ["manual_qty"] = "all" }))).Content.ReadAsStringAsync();
        Assert.Contains("больше, чем в документе", System.Net.WebUtility.HtmlDecode(page));
    }

    [Fact]
    public async Task Extra_goods_and_items_outside_the_document_are_accepted_and_go_to_1c()
    {
        var r = await DocumentAsync(10);
        using var emu = await f.PairedAsync();
        var take = (await emu.TakeAsync(r.Task)).Json;
        Assert.True(take.GetProperty("settings").GetProperty("show_plan").GetBoolean());
        Assert.False(take.GetProperty("multi_executor").GetBoolean());
        emu.Scan(r.Task, r.Box);      // 12 из 10
        emu.Scan(r.Task, r.OtherEan); // не из документа
        emu.Scan(r.Task, r.OtherEan);
        Assert.Empty(Codes(await emu.FlushAsync()));
        var sum = (await emu.DiscrepanciesAsync(r.Task)).Json;
        Assert.Equal(["surplus", "foreign"], sum.GetProperty("lines").EnumerateArray().Select(l => l.GetProperty("kind").GetString()));
        Assert.False(sum.TryGetProperty("blocked", out _));
        Assert.True((await emu.FinishAsync(r.Task, Guid.NewGuid(), comment: "Привезли лишнее")).Ok);

        using var json = JsonDocument.Parse(ApiJson.Write(await OneCApi.ResultAsync(f.Ds,
            await f.ScalarAsync<Guid>("select uuid from outbox where task_id = @Id and target = '1c'", new { r.Id }), default)));
        var root = json.RootElement;
        Assert.Equal("receipt", root.GetProperty("kind").GetString());
        Assert.Equal("Привезли лишнее", root.GetProperty("comment").GetString());
        var lines = root.GetProperty("lines").EnumerateArray().ToDictionary(l => l.GetProperty("item").GetString()!, l => l);
        Assert.Equal(12m, decimal.Parse(lines[r.Item].GetProperty("fact").ToString(), System.Globalization.CultureInfo.InvariantCulture));
        Assert.Equal(2m, decimal.Parse(lines[r.Other].GetProperty("fact").ToString(), System.Globalization.CultureInfo.InvariantCulture));
        Assert.False(lines[r.Other].TryGetProperty("plan", out var plan) && plan.ValueKind != JsonValueKind.Null); // в документе его не было
    }

    [Fact]
    public async Task Short_delivery_finishes_after_confirmation()
    {
        var r = await DocumentAsync(5);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(r.Task);
        emu.Scan(r.Task, r.Ean, qty: 3);
        await emu.FlushAsync();
        Assert.Equal("shortage", (await emu.DiscrepanciesAsync(r.Task)).Json.GetProperty("lines")[0].GetProperty("kind").GetString());
        Assert.True((await emu.FinishAsync(r.Task, Guid.NewGuid())).Ok);
    }

    [Fact]
    public async Task One_document_has_one_device()
    {
        var r = await DocumentAsync(5);
        using var first = await f.PairedAsync();
        using var second = await f.PairedAsync();
        Assert.True((await first.TakeAsync(r.Task)).Ok);
        Assert.Equal("task_taken", (await second.TakeAsync(r.Task)).ErrorCode);
        second.Scan(r.Task, r.Ean);
        Assert.Equal(["task_taken"], Codes(await second.FlushAsync()));
        Assert.Equal("task_taken", (await second.FinishAsync(r.Task, Guid.NewGuid())).ErrorCode);
        Assert.Equal(0m, await FactAsync(r));
    }

    [Fact]
    public async Task Expert_settings_can_forbid_extra_goods_separately_from_foreign_items()
    {
        try
        {
            await Level("expert");
            await SaveOpAsync(over: "forbid", foreign: "warn");
            var r = await DocumentAsync(10);
            using var emu = await f.PairedAsync();
            await emu.TakeAsync(r.Task);
            emu.Scan(r.Task, r.Box); // 12 > 10
            emu.Scan(r.Task, r.Ean, qty: 10);
            emu.Scan(r.Task, r.OtherEan);
            Assert.Equal(["over_forbidden"], Codes(await emu.FlushAsync()));
            // Товар не из документа разрешён: предел плана на него не действует ни при сканах и правках, ни при завершении.
            emu.Scan(r.Task, r.OtherEan);
            var line = await f.ScalarAsync<long>("select id from task_line where task_id = @Id and plan is null", new { r.Id });
            var set = emu.SetQty(r.Task, line, 7);
            Assert.Empty(Codes(await emu.FlushAsync()));
            Assert.Equal(17m, await FactAsync(r));
            emu.Undo(set, r.Task);
            Assert.Empty(Codes(await emu.FlushAsync()));
            Assert.Equal(12m, await FactAsync(r));
            Assert.True((await emu.FinishAsync(r.Task, Guid.NewGuid())).Ok);

            // Поставщик прислал меньше, документ исправили, когда товар уже приняли: завершить мешает только лишнее по документу.
            var late = await DocumentAsync(5);
            await emu.TakeAsync(late.Task);
            emu.Scan(late.Task, late.Ean, qty: 5);
            await emu.FlushAsync();
            await SendAsync(late.Ref, new OneCTaskLine(late.Item, 3));
            Assert.Equal("over_forbidden", (await emu.FinishAsync(late.Task, Guid.NewGuid())).ErrorCode);

            await SaveOpAsync(over: "warn", foreign: "forbid");
            emu.Scan(late.Task, late.OtherEan);
            Assert.Equal(["foreign_forbidden"], Codes(await emu.FlushAsync()));
            Assert.True((await emu.FinishAsync(late.Task, Guid.NewGuid())).Ok);
        }
        finally
        {
            await Level("simple");
        }
        await using var c = await f.Ds.OpenConnectionAsync();
        Assert.Equal(OpSettings.Defaults("receipt"), await OpSettings.LoadAsync(c, null, "receipt", default));
    }

    [Fact]
    public async Task Line_removed_from_the_document_keeps_the_received_goods()
    {
        var r = await DocumentAsync(5);
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(r.Task);
        emu.Scan(r.Task, r.Ean, qty: 2);
        await emu.FlushAsync();
        await SendAsync(r.Ref, new OneCTaskLine(r.Other, 4));
        emu.Scan(r.Task, r.Ean);
        emu.Scan(r.Task, r.OtherEan, qty: 4);
        Assert.Empty(Codes(await emu.FlushAsync()));
        Assert.Equal(7m, await FactAsync(r));
        Assert.Equal("foreign", Assert.Single((await emu.DiscrepanciesAsync(r.Task)).Json.GetProperty("lines").EnumerateArray()).GetProperty("kind").GetString());
        Assert.True((await emu.FinishAsync(r.Task, Guid.NewGuid())).Ok);
    }

    [Fact]
    public async Task Document_line_without_a_quantity_is_refused()
    {
        var r = await DocumentAsync(1);
        Assert.Contains("bad_plan", await SendAsync(Guid.NewGuid().ToString(), new OneCTaskLine(r.Item, null)));
    }
}
