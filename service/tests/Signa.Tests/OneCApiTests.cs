using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Text.Json;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Обмен с 1С (contracts/onec-api-v1.md): «1С» — HTTP-клиент, повторяющий вызовы расширения; ТСД — эмулятор.</summary>
[Collection(ServiceCollection.Name)]
public sealed class OneCApiTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private static readonly SemaphoreSlim KeyGate = new(1, 1);
    private static string? _key;
    private static ApiFixture? _keyOf;

    private async Task<HttpClient> OneCAsync(string? key = null)
    {
        await KeyGate.WaitAsync();
        try
        {
            if (_keyOf != f) (_key, _keyOf) = (await OneCApi.CreateKeyAsync(f.Ds, default), f);
        }
        finally { KeyGate.Release(); }
        var http = new HttpClient(new HttpClientHandler { ServerCertificateCustomValidationCallback = (_, _, _, _) => true })
        {
            BaseAddress = new Uri($"https://127.0.0.1:{f.ApiPort}/api/1c/v1/"),
        };
        http.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", key ?? _key);
        return http;
    }

    private static async Task<JsonElement> Post(HttpClient http, string path, object body, HttpStatusCode expected = HttpStatusCode.OK)
    {
        var r = await http.PostAsJsonAsync(path, body);
        var text = await r.Content.ReadAsStringAsync();
        Assert.True(expected == r.StatusCode, $"{path}: {(int)r.StatusCode} {text}");
        return JsonDocument.Parse(text).RootElement;
    }

    private static async Task<JsonElement> Get(HttpClient http, string path) => JsonDocument.Parse(await http.GetStringAsync(path)).RootElement;

    private static string Ref() => Guid.NewGuid().ToString();

    private static object Item(string r, string name, string[] barcodes, string unit = "шт", bool measured = false, bool deleted = false, object[]? packages = null) =>
        new { @ref = r, code = r[..8], name, unit, measured, deleted, packages = packages ?? [], barcodes = barcodes.Select(b => new { value = b }) };

    private static List<string> Errors(JsonElement reply) => reply.GetProperty("errors").EnumerateArray()
        .Select(e => e.GetProperty("code").GetString()!).ToList();

    private static JsonElement One(JsonElement reply) => Assert.Single(reply.GetProperty("tasks").EnumerateArray());
    private static string Result(JsonElement reply) => One(reply).GetProperty("result").GetString()!;

    [Fact]
    public async Task Inventory_goes_from_document_to_result_exactly_once()
    {
        using var http = await OneCAsync();
        var hello = await Post(http, "hello", new { config = "КомплекснаяАвтоматизация", config_version = "2.5", extension_version = "0.1.0" });
        Assert.Equal(1, hello.GetProperty("api").GetInt32());

        var (juice, sugar, extra, wh, user, doc) = (Ref(), Ref(), Ref(), Ref(), Ref(), Ref());
        var (ean, box, eanSugar, eanExtra) = (ApiFixture.NextEan(), ApiFixture.NextEan(), ApiFixture.NextEan(), ApiFixture.NextEan());
        var pack = Ref();
        var catalog = await Post(http, "catalog", new
        {
            warehouses = new[] { new { @ref = wh, name = "Основной" } },
            users = new[] { new { @ref = user, name = "Каримов А.", pin = "482913", lang = "uz" } },
            items = new object[]
            {
                new { @ref = juice, code = "1", name = "Сок", unit = "шт", measured = false, packages = new[] { new { @ref = pack, name = "короб", factor = "12" } },
                      barcodes = new object[] { new { value = ean }, new { value = box, package = pack } } },
                Item(sugar, "Сахар " + sugar, [eanSugar], "кг", measured: true), Item(extra, "Чай", [eanExtra]),
            },
        });
        Assert.Empty(Errors(catalog));

        object Task(string plan) => new { tasks = new[] { new { @ref = doc, kind = "inventory", number = "КА00-1", date = "2026-12-29", warehouse = wh,
            lines = new[] { new { item = juice, plan }, new { item = sugar, plan = "10.5" } } } } };
        Assert.Equal("created", Result(await Post(http, "tasks", Task("24"))));
        Assert.Equal("unchanged", Result(await Post(http, "tasks", Task("24"))));

        // ТСД: кладовщик из 1С пришёл синхронизацией, задание — в списке.
        using var emu = await f.PairedAsync();
        var users = (await emu.SyncAsync()).SelectMany(p => p.GetProperty("users").EnumerateArray()).ToList();
        var picker = users.Single(u => u.GetProperty("name").GetString() == "Каримов А.").GetProperty("uuid").GetGuid();
        var task = await f.ScalarAsync<Guid>("select uuid from task where ext_id = @doc", new { doc });
        Assert.True((await emu.TakeAsync(task, picker)).Ok);
        emu.Scan(task, box, user: picker);
        emu.Scan(task, ean, user: picker);
        emu.Scan(task, eanSugar, qty: 9.25m, user: picker);
        emu.Scan(task, eanExtra, user: picker);
        emu.Scan(task, "4600000000008", user: picker);
        await emu.FlushAsync();

        // Мерность из 1С доходит до ТСД и в задании.
        static bool Measured(IEnumerable<JsonElement> list, string name) => list.Last(i => i.GetProperty("name").GetString() == name).GetProperty("measured").GetBoolean();
        var inTask = (await emu.GetAsync($"/api/v1/tasks/{task}")).Json.GetProperty("items").EnumerateArray().ToList();
        var inCatalog = (await emu.SyncAsync("catalog")).SelectMany(p => p.GetProperty("items").EnumerateArray()).ToList();
        Assert.Equal((true, false, true), (Measured(inTask, "Сахар " + sugar), Measured(inTask, "Сок"), Measured(inCatalog, "Сахар " + sugar)));

        // План в 1С изменили, пока считают: факт сохраняется.
        var upd = One(await Post(http, "tasks", Task("30")));
        Assert.Equal(("updated", 2), (upd.GetProperty("result").GetString(), upd.GetProperty("version").GetInt32()));
        Assert.DoesNotContain((await Get(http, "results")).GetProperty("results").EnumerateArray(), r => r.GetProperty("task").GetString() == doc);
        Assert.True((await emu.FinishAsync(task, Guid.NewGuid())).Ok);
        Assert.Equal("closed", Result(await Post(http, "tasks", Task("99"))));

        // Результат приходит, пока 1С не подтвердит.
        JsonElement res = default;
        for (var i = 0; i < 2; i++) res = (await Get(http, "results?limit=100")).GetProperty("results").EnumerateArray().Single(r => r.GetProperty("task").GetString() == doc);
        var lines = res.GetProperty("lines").EnumerateArray().ToDictionary(l => l.GetProperty("item").GetString()!);
        Assert.Equal((13m, 30m), (lines[juice].Dec("fact"), lines[juice].Dec("plan")));
        Assert.Equal((9.25m, 10.5m), (lines[sugar].Dec("fact"), lines[sugar].Dec("plan")));
        Assert.Equal(1m, lines[extra].Dec("fact"));
        Assert.False(lines[extra].TryGetProperty("plan", out _));
        Assert.Equal("4600000000008", res.GetProperty("unknown")[0].GetProperty("value").GetString());
        Assert.Equal(user, res.GetProperty("users")[0].GetString());

        // 1С не смогла → «Повторить» → документ создан; повтор подтверждения безвреден.
        var uuid = res.GetProperty("uuid").GetGuid();
        await Post(http, $"results/{uuid}", new { ok = false, error = "Не заполнена организация" });
        Assert.Equal("error", await f.ScalarAsync<string>("select status from task where uuid = @task", new { task }));
        Assert.Contains("Не заполнена организация", await f.Panel.GetStringAsync(f.PanelUrl("/tasks/" + await f.ScalarAsync<long>("select id from task where uuid = @task", new { task }))));
        Assert.Equal(doc, (await Get(http, $"results/{uuid}")).GetProperty("task").GetString());
        for (var i = 0; i < 2; i++) await Post(http, $"results/{uuid}", new { ok = true, documents = new[] { new { @ref = Ref(), name = "Пересчёт 1" } } });
        await Post(http, $"results/{uuid}", new { ok = false, error = "поздно" }, HttpStatusCode.Conflict);
        Assert.Equal("done", await f.ScalarAsync<string>("select status from task where uuid = @task", new { task }));
        Assert.DoesNotContain((await Get(http, "results?limit=100")).GetProperty("results").EnumerateArray(), r => r.GetProperty("task").GetString() == doc);
    }

    [Fact]
    public async Task Shared_barcode_counts_the_item_chosen_on_the_device()
    {
        using var http = await OneCAsync();
        var (red, blue, wh, doc, pack) = (Ref(), Ref(), Ref(), Ref(), Ref());
        var (common, own) = (ApiFixture.NextEan(), ApiFixture.NextEan());
        // Общий код товара: у красной это штука, у синей — короб × 12.
        Assert.Empty(Errors(await Post(http, "catalog", new
        {
            warehouses = new[] { new { @ref = wh, name = "Основной" } },
            items = new object[]
            {
                Item(red, "Футболка, красная", [common, own]),
                new { @ref = blue, code = "2", name = "Футболка, синяя", unit = "шт", packages = new[] { new { @ref = pack, name = "короб", factor = "12" } },
                      barcodes = new[] { new { value = common, package = pack } } },
            },
        })));
        await Post(http, "tasks", new { tasks = new[] { new { @ref = doc, kind = "inventory", number = "КА00-7", date = "2026-12-29", warehouse = wh,
            lines = new[] { new { item = red, plan = "5" }, new { item = blue, plan = "24" } } } } });
        var task = await f.ScalarAsync<Guid>("select uuid from task where ext_id = @doc", new { doc });
        async Task<long> Id(string r) => await f.ScalarAsync<long>("select id from item where ext_id = @r", new { r });
        var (redId, blueId) = (await Id(red), await Id(blue));

        using var emu = await f.PairedAsync();
        var sent = (await emu.SyncAsync("catalog")).SelectMany(p => p.GetProperty("barcodes").EnumerateArray())
            .Where(x => x.GetProperty("value").GetString() == common && !x.GetProperty("deleted").GetBoolean()).Select(x => x.GetProperty("item").GetInt64());
        Assert.Equal(new[] { redId, blueId }.Order(), sent.Order());

        Assert.True((await emu.TakeAsync(task)).Ok);
        emu.Scan(task, common, item: redId);
        emu.Scan(task, common, item: blueId);
        emu.Scan(task, own); // один владелец — выбор не нужен
        var lost = emu.Scan(task, common); // без выбора — не наугад
        await emu.FlushAsync();
        async Task<decimal> Fact(long item) => await f.ScalarAsync<decimal>(
            "select l.fact from task_line l join task t on t.id = l.task_id where t.uuid = @task and l.item_id = @item", new { task, item });
        Assert.Equal((2m, 12m), (await Fact(redId), await Fact(blueId)));
        Assert.True(await f.ScalarAsync<bool>("select item_id is null and reject is null from scan_event where uuid = @lost", new { lost }));

        // Код остался у одного товара — снова без выбора.
        Assert.Empty(Errors(await Post(http, "catalog", new { items = new[] { Item(blue, "Футболка, синяя", []) } })));
        emu.Scan(task, common);
        await emu.FlushAsync();
        Assert.Equal(3m, await Fact(redId));
    }

    [Fact]
    public async Task Barcodes_follow_1c()
    {
        using var http = await OneCAsync();
        var (a, b) = (Ref(), Ref());
        var (e1, e2) = (ApiFixture.NextEan(), ApiFixture.NextEan());
        async Task<string?> Owner(string code) => await f.ScalarAsync<string>("select i.ext_id from barcode b join item i on i.id = b.item_id where b.value = @code and not b.deleted", new { code });

        // Код был у товара из Excel — переходит к товару 1С.
        var s = await f.SeedAsync();
        Assert.Empty(Errors(await Post(http, "catalog", new { items = new[] { Item(a, "А", [e1, s.EanC]) } })));
        Assert.Equal(a, await Owner(s.EanC));

        // Второй товар 1С с тем же кодом: владельцев двое.
        Assert.Empty(Errors(await Post(http, "catalog", new { items = new[] { Item(b, "Б", [e1, e2]) } })));
        Assert.Equal(2L, await f.ScalarAsync<long>("select count(*) from barcode where value = @e1 and not deleted", new { e1 }));
        Assert.Equal(b, await Owner(e2));

        // Обмен кодами в одной порции.
        Assert.Empty(Errors(await Post(http, "catalog", new { items = new[] { Item(a, "А", [e2]), Item(b, "Б", [e1]) } })));
        Assert.Equal((b, a), (await Owner(e1), await Owner(e2)));

        // Повтор того же ничего не меняет — ТСД нечего загружать.
        var rev = await f.ScalarAsync<long>("select max(rev) from (select rev from barcode union all select rev from item) x");
        await Post(http, "catalog", new { items = new[] { Item(a, "А", [e2]), Item(b, "Б", [e1]) } });
        Assert.Equal(rev, await f.ScalarAsync<long>("select max(rev) from (select rev from barcode union all select rev from item) x"));

        // Список кодов не передан — не меняется; товар удалён — код свободен.
        await Post(http, "catalog", new { items = new[] { new { @ref = a, code = "1", name = "А2" } } });
        Assert.Equal(a, await Owner(e2));
        await Post(http, "catalog", new { items = new[] { Item(a, "А2", [], deleted: true) } });
        Assert.Null(await Owner(e2));
    }

    [Fact]
    public async Task Shared_package_belongs_to_each_item()
    {
        using var http = await OneCAsync();
        var (a, b, pack) = (Ref(), Ref(), Ref());
        var box = new object[] { new { @ref = pack, name = "короб", factor = 6 } };
        Assert.Empty(Errors(await Post(http, "catalog", new { items = new[] { Item(a, "А", [], packages: box), Item(b, "Б", [], packages: box) } })));
        Assert.Equal(2, await f.ScalarAsync<long>("select count(*) from package where ext_id like '%' || @pack and not deleted", new { pack }));
        await Post(http, "catalog", new { items = new[] { Item(a, "А", []) } });
        Assert.Equal(1, await f.ScalarAsync<long>("select count(*) from package where ext_id like '%' || @pack and not deleted", new { pack }));
    }

    [Fact]
    public async Task Bad_rows_are_reported_and_do_not_stop_the_batch()
    {
        using var http = await OneCAsync();
        var (ok, twice) = (Ref(), Ref());
        var r = await Post(http, "catalog", new
        {
            items = new object[]
            {
                Item(ok, "Хороший", ["http://site.uz", ApiFixture.NextEan()]), new { name = "Без ссылки" }, new { @ref = Ref(), name = " " },
                Item(twice, "Раз", []), Item(twice, "Два", []),
                new { @ref = Ref(), name = "Упаковки", packages = new[] { new { @ref = Ref(), name = "ноль", factor = 0 } }, barcodes = new[] { new { value = ApiFixture.NextEan(), package = "нет" } } },
            },
        });
        Assert.Equal(new[] { "bad_barcode", "bad_factor", "duplicate_ref", "name_required", "package_not_found", "ref_required" }, Errors(r).Order(StringComparer.Ordinal));
        Assert.Equal(3, r.GetProperty("applied").GetProperty("items").GetInt32());
        Assert.Equal("Раз", await f.ScalarAsync<string>("select name from item where ext_id = @twice", new { twice }));
        await Post(http, "catalog", new { items = Enumerable.Range(0, OneCApi.MaxObjects + 1).Select(_ => new { }) }, HttpStatusCode.BadRequest);
    }

    [Fact]
    public async Task Bad_task_changes_nothing()
    {
        using var http = await OneCAsync();
        var (item, doc) = (Ref(), Ref());
        await Post(http, "catalog", new { items = new[] { Item(item, "Т", []) } });
        async Task<string?> Code(object task) => One(await Post(http, "tasks", new { tasks = new[] { task } })).GetProperty("code").GetString();

        Assert.Equal("item_not_found", await Code(new { @ref = doc, kind = "inventory", number = "1", lines = new[] { new { item = Ref() } } }));
        Assert.Equal("warehouse_not_found", await Code(new { @ref = doc, kind = "inventory", number = "1", warehouse = Ref() }));
        Assert.Equal("duplicate_line", await Code(new { @ref = doc, kind = "inventory", number = "1", lines = new[] { new { item }, new { item } } }));
        Assert.Equal("bad_plan", await Code(new { @ref = doc, kind = "inventory", number = "1", lines = new[] { new { item, plan = "1.2345" } } }));
        Assert.Equal("bad_kind", await Code(new { @ref = doc, kind = "shipment", number = "1" })); // приложение ещё не умеет
        Assert.Equal(0, await f.ScalarAsync<long>("select count(*) from task where ext_id = @doc", new { doc }));
    }

    [Fact]
    public async Task Cancelled_document_leaves_tsd_and_can_come_back_with_scans()
    {
        using var http = await OneCAsync();
        var (a, b, doc) = (Ref(), Ref(), Ref());
        var (ea, eb) = (ApiFixture.NextEan(), ApiFixture.NextEan());
        await Post(http, "catalog", new { items = new[] { Item(a, "А", [ea]), Item(b, "Б", [eb]) } });
        object Doc(params string[] items) => new { tasks = new[] { new { @ref = doc, kind = "inventory", number = "2", lines = items.Select(i => new { item = i, plan = 5 }) } } };
        await Post(http, "tasks", Doc(a, b));
        using var emu = await f.PairedAsync();
        var task = await f.ScalarAsync<Guid>("select uuid from task where ext_id = @doc", new { doc });
        await emu.TakeAsync(task);
        emu.Scan(task, eb);
        await emu.FlushAsync();

        Assert.Equal("cancelled", Result(await Post(http, "tasks", new { tasks = new[] { new { @ref = doc, cancelled = true } } })));
        Assert.Equal("task_cancelled", (await emu.TakeAsync(task)).ErrorCode);
        Assert.Equal("paused", One(await Post(http, "tasks", Doc(a))).GetProperty("status").GetString());
        // Строку «Б» из документа убрали, но её уже считали: она остаётся в результате без плана.
        await emu.TakeAsync(task);
        await emu.FinishAsync(task, Guid.NewGuid());
        var res = (await Get(http, "results?limit=100")).GetProperty("results").EnumerateArray().Single(r => r.GetProperty("task").GetString() == doc);
        var line = res.GetProperty("lines").EnumerateArray().Single(l => l.GetProperty("item").GetString() == b);
        Assert.Equal(1m, line.Dec("fact"));
        Assert.False(line.TryGetProperty("plan", out _));
        // Неизвестный документ отменять нечего.
        Assert.Equal("cancelled", Result(await Post(http, "tasks", new { tasks = new[] { new { @ref = Ref(), cancelled = true } } })));
    }

    [Fact]
    public async Task Users_keep_pin_and_do_not_share_it()
    {
        using var http = await OneCAsync();
        var (u1, u2) = (Ref(), Ref());
        Assert.Empty(Errors(await Post(http, "catalog", new { users = new[] { new { @ref = u1, name = "Первый", pin = "771133" } } })));
        async Task<string> Hash(string r) => await f.ScalarAsync<string>("select pin_hash from app_user where ext_id = @r", new { r });
        var hash = await Hash(u1);
        await Post(http, "catalog", new { users = new object[] { new { @ref = u1, name = "Первый", pin = "771133" }, new { @ref = Ref(), name = "Третий" } } });
        Assert.Equal(hash, await Hash(u1));
        Assert.Equal(["pin_taken", "bad_pin"], Errors(await Post(http, "catalog", new { users = new[] { new { @ref = u2, name = "Второй", pin = "771133" } } }))
            .Concat(Errors(await Post(http, "catalog", new { users = new[] { new { @ref = u2, name = "Второй", pin = "12" } } }))));
        // Кладовщика из 1С в панели не правят.
        var id = await f.ScalarAsync<long>("select id from app_user where ext_id = @u1", new { u1 });
        var page = await (await f.Panel.PostAsync(f.PanelUrl("/users/save"), new FormUrlEncodedContent(new Dictionary<string, string>
            { ["id"] = id.ToString(), ["name"] = "Другое", ["role"] = "picker", ["lang"] = "ru", ["active"] = "1" }))).Content.ReadAsStringAsync();
        Assert.Contains("заведён в 1С", page);
        Assert.Equal("Первый", await f.ScalarAsync<string>("select name from app_user where id = @id", new { id }));
    }

    [Fact]
    public async Task Only_the_current_key_opens_and_only_on_the_api_port()
    {
        using (var bad = await OneCAsync("signa-чужой".Replace("чужой", "wrong")))
            await Post(bad, "hello", new { }, HttpStatusCode.Unauthorized);
        using var old = await OneCAsync();
        var page = await (await f.Panel.PostAsync(f.PanelUrl("/settings/onec/key"), null)).Content.ReadAsStringAsync();
        var key = System.Text.RegularExpressions.Regex.Match(page, "signa-[0-9a-f]{48}").Value;
        Assert.NotEmpty(key);
        _key = key;
        await Post(old, "hello", new { }, HttpStatusCode.Unauthorized);
        using var now = await OneCAsync();
        await Post(now, "hello", new { config = "УправлениеТорговлей" });
        var settings = await f.Panel.GetStringAsync(f.PanelUrl("/settings"));
        Assert.Contains("УправлениеТорговлей", settings);
        Assert.DoesNotContain(key, settings); // показывается один раз
        Assert.NotEqual(HttpStatusCode.OK, (await f.Panel.PostAsync(f.PanelUrl("/api/1c/v1/hello"), null)).StatusCode);
    }
}
