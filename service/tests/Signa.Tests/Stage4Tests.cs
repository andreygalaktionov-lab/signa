using System.Net;
using System.Text;
using System.Text.Json;
using Dapper;
using Signa.Exchange.Import;
using Signa.Service.Api;
using Signa.Service.Security;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>
/// Этап 4: пользователи в панели (до ТСД — через sync base), «показывать план» (настройка панели, задание, колонка Excel),
/// совместимость подписи и хеша PIN с приложением ТСД (векторы, полученные на одной стороне и проверенные на другой).
/// </summary>
[Collection(ServiceCollection.Name)]
public sealed class Stage4Tests(ApiFixture f) : IClassFixture<ApiFixture>
{
    // Ключ P-256 только для тестов (сгенерирован службой; тот же вектор — в app: SignerTest).
    private const string Spki = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEmBRdRywEjj/Nuc/GcBdEzo8pw7JYgLfP7L0IcsOEU9uAagxk7yovNxI5Qv/AtyYGYyq9jId0iIjJhTUonvCc7Q==";

    [Fact]
    public void Signature_vectors_cross_check_with_android()
    {
        var key = Convert.FromBase64String(Spki);
        Assert.True(DeviceAuth.IsP256Spki(key));

        // Подпись службы (.NET, DER) — её же проверяет приложение (SignerTest.serviceVectorVerifies).
        var body = Encoding.UTF8.GetBytes("{\"events\":[]}");
        var canonical = DeviceAuth.Canonical("post", "/api/v1/scans?x=%D0%B0", 42, body);
        Assert.Equal("POST\n/api/v1/scans?x=%D0%B0\n42\n24de1c4a19c43ad41b013f13dcd858c17b0daa7f33a53f19913e5b11366d1c2e", canonical);
        Assert.True(DeviceAuth.Verify(key, canonical,
            Convert.FromBase64String("MEUCIFNIIcC6OiRs/4M2ijJmCFZljfwi5lM3mjn5Q5g1NrWEAiEApA49k6dfOtOOeynxLU9P+8B4TEh+txoj32EcTa0LVS0=")));

        // Подпись Java (Signature("SHA256withECDSA"), как Android Keystore) тем же ключом — служба принимает.
        var body2 = Encoding.UTF8.GetBytes("{\"uuid\":\"6f1c0d5e-0000-4000-8000-000000000001\"}");
        var canonical2 = DeviceAuth.Canonical("POST", "/api/v1/tasks/6f1c0d5e-0000-4000-8000-000000000002/finish", 7, body2);
        Assert.Equal("POST\n/api/v1/tasks/6f1c0d5e-0000-4000-8000-000000000002/finish\n7\n6f18410d399d883e82db76bb8d9ca425064bf63c34144533be3a0363d61d0c1f", canonical2);
        var javaSig = Convert.FromBase64String("MEUCIQCXjJ/rXWzGKdFHYn22HcKU47w0o6vzt523YdtcVAeOjQIgFBHLj7EbSL4pil8dXr4RyhQEMs29WYhyG6wyov2CcNk=");
        Assert.True(DeviceAuth.Verify(key, canonical2, javaSig));
        Assert.False(DeviceAuth.Verify(key, canonical2.Replace("\n7\n", "\n8\n"), javaSig));
    }

    [Fact]
    public void Pin_hash_format_matches_tsd()
    {
        var salt = Enumerable.Range(1, 16).Select(i => (byte)i).ToArray();
        // Та же строка — в app: PinTest (Kotlin Pin.hash с той же солью).
        const string expected = "pbkdf2$20000$AQIDBAUGBwgJCgsMDQ4PEA==$Lxzb3W3RugthZCLfRdjrGHqveXcdTKUHQLmbZARY/+A=";
        Assert.Equal(expected, PinHash.Hash("4821", 20_000, salt));
        Assert.True(PinHash.Verify("4821", expected));
        Assert.False(PinHash.Verify("4822", expected));
        Assert.False(PinHash.Verify("4821", "pbkdf2$x$y$z"));
        Assert.True(PinHash.Verify("123456", PinHash.Hash("123456")));
        Assert.True(PinHash.IsValidPin("1234") && PinHash.IsValidPin("123456"));
        Assert.False(PinHash.IsValidPin("123") || PinHash.IsValidPin("1234567") || PinHash.IsValidPin("12a4") || PinHash.IsValidPin("١٢٣٤"));
        Assert.Equal("4f0ad0bd86bcfe1fd7b9b67c94b8a31e4cd8c39b98d6f80ed1cf4c87e4ec0a8a".Length, PinHash.BadgeHash("SGU00001").Length);
        Assert.Equal(PinHash.BadgeHash("SGU00001"), PinHash.BadgeHash(" SGU00001 "));
    }

    private Task<HttpResponseMessage> PostForm(string path, params (string, string)[] fields) =>
        f.Panel.PostAsync(f.PanelUrl(path), new FormUrlEncodedContent(fields.Select(x => new KeyValuePair<string, string>(x.Item1, x.Item2))));

    private static string Pin4() => Random.Shared.Next(1000, 999_999).ToString();

    [Fact]
    public async Task Users_page_create_edit_deactivate_and_sync_to_tsd()
    {
        using var emu = await f.PairedAsync();
        await emu.SyncAsync();
        var tag = Guid.NewGuid().ToString("N")[..6];
        var pin = Pin4();
        var badge = "SGU-" + tag;

        // Создание.
        var create = await PostForm("/users/save", ("name", "Шахзод " + tag), ("role", "admin"), ("pin", pin), ("badge", badge), ("lang", "uz"), ("active", "1"));
        Assert.Equal(HttpStatusCode.Redirect, create.StatusCode);
        var list = await (await f.Panel.GetAsync(f.PanelUrl("/users?lang=en"))).Content.ReadAsStringAsync();
        Assert.Contains("Шахзод " + tag, list);
        Assert.Contains("Administrator", list);
        var row = await f.ScalarAsync<long>("select id from app_user where name = @n", new { n = "Шахзод " + tag });
        var stored = await f.ScalarAsync<string>("select pin_hash from app_user where id = @row", new { row });
        Assert.StartsWith("pbkdf2$20000$", stored);
        Assert.True(PinHash.Verify(pin, stored));
        Assert.Equal(PinHash.BadgeHash(badge), await f.ScalarAsync<string>("select badge_hash from app_user where id = @row", new { row }));
        Assert.Equal(1, await f.ScalarAsync<int>("select count(*)::int from audit_log where action = 'user.create' and details->>'user' = @r", new { r = row.ToString() }));

        // На ТСД — через sync base: роль, хеш PIN, хеш бейджа, язык.
        var u = (await emu.SyncAsync()).SelectMany(p => p.GetProperty("users").EnumerateArray()).Last(x => x.GetProperty("name").GetString() == "Шахзод " + tag);
        Assert.Equal("admin", u.GetProperty("role").GetString());
        Assert.Equal(stored, u.GetProperty("pin_hash").GetString());
        Assert.Equal(PinHash.BadgeHash(badge), u.GetProperty("badge_hash").GetString());
        Assert.Equal("uz", u.GetProperty("lang").GetString());
        Assert.False(u.GetProperty("deleted").GetBoolean());

        // Тот же PIN другому действующему — нельзя; неверный PIN и пустое имя — ошибка, пользователь не создан.
        var dup = await PostForm("/users/save", ("name", "Дубль " + tag), ("role", "picker"), ("pin", pin), ("lang", "ru"), ("active", "1"));
        Assert.Equal(HttpStatusCode.OK, dup.StatusCode);
        Assert.Contains("уже у другого", await dup.Content.ReadAsStringAsync());
        Assert.Contains("от 4 до 6", await (await PostForm("/users/save", ("name", "X" + tag), ("role", "picker"), ("pin", "12a"), ("lang", "ru"), ("active", "1"))).Content.ReadAsStringAsync());
        Assert.Contains("Укажите имя", await (await PostForm("/users/save", ("name", " "), ("role", "picker"), ("pin", "1234"), ("lang", "ru"), ("active", "1"))).Content.ReadAsStringAsync());
        Assert.Contains("уже у другого", await (await PostForm("/users/save", ("name", "Бейдж " + tag), ("role", "picker"), ("pin", Pin4()), ("badge", badge), ("lang", "ru"), ("active", "1"))).Content.ReadAsStringAsync());
        Assert.Equal(0, await f.ScalarAsync<int>("select count(*)::int from app_user where name in (@a, @b, @c)", new { a = "Дубль " + tag, b = "X" + tag, c = "Бейдж " + tag }));

        // Правка без PIN — PIN остаётся; роль и имя меняются. Страница правки открывается.
        Assert.Contains("Шахзод " + tag, await (await f.Panel.GetAsync(f.PanelUrl($"/users/{row}"))).Content.ReadAsStringAsync());
        Assert.Equal(HttpStatusCode.Redirect, (await PostForm("/users/save", ("id", row.ToString()), ("name", "Шахзод А. " + tag), ("role", "admin"), ("pin", ""), ("lang", "uz"), ("active", "1"))).StatusCode);
        Assert.Equal(stored, await f.ScalarAsync<string>("select pin_hash from app_user where id = @row", new { row }));
        Assert.Equal("admin", await f.ScalarAsync<string>("select role from app_user where id = @row", new { row }));
        var edited = (await emu.SyncAsync()).SelectMany(p => p.GetProperty("users").EnumerateArray()).Single(x => x.GetProperty("name").GetString() == "Шахзод А. " + tag);
        Assert.Equal("admin", edited.GetProperty("role").GetString());

        // Отключение: на ТСД — deleted; PIN освобождается для другого пользователя.
        Assert.Equal(HttpStatusCode.Redirect, (await PostForm($"/users/{row}/active", ("on", "0"))).StatusCode);
        var off = (await emu.SyncAsync()).SelectMany(p => p.GetProperty("users").EnumerateArray()).Single(x => x.GetProperty("name").GetString() == "Шахзод А. " + tag);
        Assert.True(off.GetProperty("deleted").GetBoolean());
        Assert.Equal(HttpStatusCode.Redirect, (await PostForm("/users/save", ("name", "Новый " + tag), ("role", "picker"), ("pin", pin), ("badge", badge), ("lang", "ru"), ("active", "1"))).StatusCode);
        // Включить обратно нельзя, пока его бейдж у другого действующего.
        var back = await PostForm($"/users/{row}/active", ("on", "1"));
        Assert.Contains("conflict=1", back.Headers.Location!.ToString());
        Assert.False(await f.ScalarAsync<bool>("select active from app_user where id = @row", new { row }));
        // Чужой Origin — отказ.
        using var foreign = new HttpRequestMessage(HttpMethod.Post, f.PanelUrl($"/users/{row}/active")) { Content = new FormUrlEncodedContent([new("on", "1")]) };
        foreign.Headers.Add("Origin", "http://evil.example");
        Assert.Equal(HttpStatusCode.Forbidden, (await f.Panel.SendAsync(foreign)).StatusCode);
    }

    [Fact]
    public async Task Show_plan_default_setting_task_override_and_version()
    {
        await using (var c = await f.Ds.OpenConnectionAsync())
            await c.ExecuteAsync("delete from setting where key = 'tsd.show_plan_default'");
        using var emu = await f.PairedAsync();
        var s = await f.SeedAsync();

        // По умолчанию — слепой пересчёт: плана нет ни в take, ни в списке.
        var t1 = (await emu.TakeAsync(s.Task)).Json;
        Assert.False(t1.GetProperty("settings").GetProperty("show_plan").GetBoolean());
        Assert.All(t1.GetProperty("lines").EnumerateArray(), l => Assert.False(l.TryGetProperty("plan", out _)));
        Assert.False(ListItem(await emu.GetAsync("/api/v1/tasks?kind=inventory"), s.Task).TryGetProperty("plan", out _));
        var v1 = t1.GetProperty("version").GetInt32();

        // Настройка панели «показывать по умолчанию» — план виден, версия открытого задания выросла, настройка — в sync.
        await emu.SyncAsync();
        var settings = await (await f.Panel.GetAsync(f.PanelUrl("/settings"))).Content.ReadAsStringAsync();
        Assert.Contains("name=\"show_plan\"", settings);
        Assert.Equal(HttpStatusCode.OK, (await PostForm("/settings/show_plan", ("show_plan", "1"))).StatusCode);
        var t2 = (await emu.GetAsync($"/api/v1/tasks/{s.Task}?version={v1}")).Json;
        Assert.False(t2.TryGetProperty("unchanged", out _));
        Assert.Equal(v1 + 1, t2.GetProperty("version").GetInt32());
        Assert.True(t2.GetProperty("settings").GetProperty("show_plan").GetBoolean());
        Assert.Equal(10m, t2.GetProperty("lines").EnumerateArray().Single(l => l.GetProperty("id").GetInt64() == s.LineA).Dec("plan"));
        Assert.Equal(15m, ListItem(await emu.GetAsync("/api/v1/tasks?kind=inventory"), s.Task).Dec("plan"));
        var synced = (await emu.SyncAsync()).SelectMany(p => p.GetProperty("settings").EnumerateArray()).Single(x => x.GetProperty("key").GetString() == TaskApi.ShowPlanDefaultKey);
        Assert.True(synced.GetProperty("value").GetBoolean());

        // Внешний адрес: ошибочный не сохраняется и остаётся в поле, верный — в QR последним и в sync; убранный — пустая строка.
        async Task<string> Ext(string a) => await (await PostForm("/settings/external", ("address", a))).Content.ReadAsStringAsync();
        Assert.Contains("value=\"192.168.1.5\"", await Ext("192.168.1.5"));
        Assert.Contains("value=\"84.54.70.10:7443\"".Replace("7443", f.ApiPort.ToString(System.Globalization.CultureInfo.InvariantCulture)), await Ext("84.54.70.10"));
        var pairing = System.Net.WebUtility.HtmlDecode(await (await PostForm("/devices/pair")).Content.ReadAsStringAsync());
        Assert.Contains($",84.54.70.10:{f.ApiPort}&c=", pairing);
        async Task<string?> ExtSynced() => (await emu.SyncAsync()).SelectMany(p => p.GetProperty("settings").EnumerateArray())
            .Single(x => x.GetProperty("key").GetString() == ExternalAddress.Key).GetProperty("value").GetString();
        Assert.Equal($"84.54.70.10:{f.ApiPort}", await ExtSynced());
        await Ext("");
        Assert.Equal("", await ExtSynced());

        // Задание со своим «нет» — план скрыт при включённой настройке; страница задания показывает выбор.
        var card = await (await f.Panel.GetAsync(f.PanelUrl($"/tasks/{s.TaskId}"))).Content.ReadAsStringAsync();
        Assert.Contains("name=\"show_plan\"", card);
        Assert.Equal(HttpStatusCode.Redirect, (await PostForm($"/tasks/{s.TaskId}/show_plan", ("show_plan", "0"))).StatusCode);
        var t3 = (await emu.GetAsync($"/api/v1/tasks/{s.Task}")).Json;
        Assert.False(t3.GetProperty("settings").GetProperty("show_plan").GetBoolean());
        Assert.Equal(v1 + 2, t3.GetProperty("version").GetInt32());
        // Своё значение задания не зависит от настройки: выключение настройки версию этого задания не меняет.
        Assert.Equal(HttpStatusCode.OK, (await PostForm("/settings/show_plan")).StatusCode);
        Assert.Equal(v1 + 2, await f.ScalarAsync<int>("select version from task where id = @id", new { id = s.TaskId }));
        // «По умолчанию» снимает своё значение.
        await PostForm($"/tasks/{s.TaskId}/show_plan", ("show_plan", ""));
        Assert.False(await f.ScalarAsync<bool>("select settings ? 'show_plan' from task where id = @id", new { id = s.TaskId }));
    }

    private static JsonElement ListItem(Emulator.ApiReply r, Guid task) =>
        r.Json.EnumerateArray().Single(x => x.GetProperty("uuid").GetGuid() == task);

    [Fact]
    public async Task Excel_show_plan_column_sets_task_setting()
    {
        var dir = TestPaths.NewTempDir("xl4");
        try
        {
            var ean = ApiFixture.NextEan();
            var n1 = "ИНВ-П-" + Guid.NewGuid().ToString("N")[..6];
            var n2 = "ИНВ-С-" + Guid.NewGuid().ToString("N")[..6];
            var path = await Xlsx.WriteAsync(dir, "Задания.xlsx",
            [
                ["Операция", "Номер", "Штрихкод", "Наименование", "Количество", "Показывать план"],
                ["Инвентаризация", n1, ean, "Товар плана", "3", "да"],
                ["Инвентаризация", n1, ApiFixture.NextEan(), "Товар плана 2", "4", ""],
                ["Инвентаризация", n2, ean, "Товар плана", "5", ""],
                ["Инвентаризация", n2 + "x", ean, "Товар плана", "5", "может быть"],
            ]);
            var svc = new ImportService(f.Ds, Path.Combine(dir, "inbox"));
            StoredFile file;
            await using (var fs = File.OpenRead(path)) file = await svc.StoreAsync(fs, "Задания.xlsx");
            var r = await svc.CommitAsync(ImportKind.Tasks, file, new ImportOptions { Lang = "ru" });
            Assert.True(r.Committed);
            Assert.Single(r.Errors);
            Assert.Contains("Показывать план", r.Errors[0].Text("ru"));
            Assert.True(await f.ScalarAsync<bool>("select (settings->>'show_plan')::boolean from task where number = @n1", new { n1 }));
            Assert.False(await f.ScalarAsync<bool>("select settings ? 'show_plan' from task where number = @n2", new { n2 }));

            // Шаблон содержит колонку на трёх языках.
            foreach (var (lang, header) in new[] { ("ru", "Показывать план"), ("uz", "Rejani koʻrsatish"), ("en", "Show plan") })
            {
                var t = await f.Panel.GetAsync(f.PanelUrl($"/exchange/template/tasks?file_lang={lang}"));
                Assert.Contains(header, Xlsx.Read(await t.Content.ReadAsByteArrayAsync()).Values.Single()[0]);
            }

            // Повторная загрузка с «нет» меняет значение и версию задания в работе.
            var v = await f.ScalarAsync<int>("select version from task where number = @n1", new { n1 });
            var path2 = await Xlsx.WriteAsync(dir, "Задания2.xlsx",
            [
                ["Операция", "Номер", "Штрихкод", "Количество", "Show plan"],
                ["Инвентаризация", n1, ean, "3", "no"],
            ]);
            await using (var fs = File.OpenRead(path2)) file = await svc.StoreAsync(fs, "Задания2.xlsx");
            Assert.True((await svc.CommitAsync(ImportKind.Tasks, file, new ImportOptions { Lang = "ru" })).Committed);
            Assert.False(await f.ScalarAsync<bool>("select (settings->>'show_plan')::boolean from task where number = @n1", new { n1 }));
            Assert.True(await f.ScalarAsync<int>("select version from task where number = @n1", new { n1 }) > v);
        }
        finally
        {
            TestPaths.TryDelete(dir);
        }
    }
}
