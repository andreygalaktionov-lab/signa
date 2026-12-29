using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Dapper;
using Signa.Emulator;
using Signa.Service.Api;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>
/// Контрактные тесты API ТСД (contracts/tsd-api-v1.md) на службе целиком по HTTPS с закреплённым сертификатом:
/// подключение, подпись и повтор, синхронизация, задания, сканы, отмена, сбор ШК, устройство, панель «Устройства».
/// Клиент — эмулятор ТСД (Signa.Emulator), который реализует контракт независимо от кода службы.
/// </summary>
[Collection(ServiceCollection.Name)]
public sealed class TsdApiTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    // ------------------------------------------------------------------ подключение

    [Fact]
    public async Task Pair_gives_device_and_code_is_single_use()
    {
        var qr = await f.NewQrAsync();
        Assert.Contains("v=1", qr);
        Assert.Contains($"fp={f.CertSha256}", qr);
        using var a = new TsdEmulator(qr);
        var r = await a.PairAsync();
        Assert.True(r.Ok, r.Json.ToString());
        Assert.Equal(f.CertSha256, r.Json.GetProperty("server_cert_sha256").GetString());
        Assert.StartsWith("ТСД-", r.Json.GetProperty("name").GetString());
        Assert.NotEqual(Guid.Empty, a.DeviceUuid);

        // Повтор с тем же ключом (ответ потерялся) — то же устройство.
        var again = await a.PairAsync();
        Assert.Equal(a.DeviceUuid.ToString(), again.Json.GetProperty("device_uuid").GetString());

        // Тот же код другим ТСД — нельзя.
        using var b = new TsdEmulator(qr);
        var other = await b.PairAsync();
        Assert.Equal(410, other.Status);
        Assert.Equal("pairing_expired", other.ErrorCode);
        Assert.Equal("err.pairing_expired", other.Json.GetProperty("error").GetProperty("message_key").GetString());

        // Просроченный код.
        var expired = await f.NewQrAsync();
        await f.ScalarAsync<int>("update pairing_code set expires_at = now() - interval '1 second' where used_at is null");
        using var cExp = new TsdEmulator(expired);
        Assert.Equal("pairing_expired", (await cExp.PairAsync()).ErrorCode);
    }

    [Fact]
    public async Task Pair_by_code_without_qr_proves_the_code_on_both_sides()
    {
        // Общий вектор с приложением (PairingCodeTest.kt).
        Assert.Equal("71754677cd54b6843a1cef95021eccd9f5b44f7e4b79c3d1681418272eb2f306", Pairing.Proof("device", Pairing.Hash("7K2MX-94TQA"), new string('a', 64), "AAAA"));

        var qr = await f.NewQrAsync();
        var code = System.Text.RegularExpressions.Regex.Match(qr, "[?&]c=([^&]+)").Groups[1].Value;
        using var ec = System.Security.Cryptography.ECDsa.Create(System.Security.Cryptography.ECCurve.NamedCurves.nistP256);
        var pub = Convert.ToBase64String(ec.ExportSubjectPublicKeyInfo());
        using var emu = new TsdEmulator(qr);
        async Task<ApiReply> Send(string cert)
        {
            var body = new JsonObject { ["proof"] = Pairing.Proof("device", Pairing.Hash(code), cert, pub), ["public_key"] = pub };
            using var req = emu.BuildRequest(HttpMethod.Post, "/api/v1/pair", Encoding.UTF8.GetBytes(body.ToJsonString()), sign: false);
            return await emu.SendAsync(req);
        }

        // Компьютер посередине показал ТСД свой сертификат — доказательство к нашей службе не подходит.
        Assert.Equal("pairing_expired", (await Send(new string('0', 64))).ErrorCode);

        var ok = await Send(f.CertSha256);
        Assert.True(ok.Ok, ok.Json.ToString());
        Assert.Equal(Pairing.Proof("service", Pairing.Hash(code), f.CertSha256, pub), ok.Json.GetProperty("proof").GetString());
        // Повтор тем же ключом — то же устройство.
        Assert.Equal(ok.Json.GetProperty("device_uuid").GetString(), (await Send(f.CertSha256)).Json.GetProperty("device_uuid").GetString());
    }

    [Fact]
    public async Task Pair_rejects_bad_public_key_and_wrong_certificate()
    {
        var qr = await f.NewQrAsync();
        using var emu = new TsdEmulator(qr);
        using var req = emu.BuildRequest(HttpMethod.Post, "/api/v1/pair",
            Encoding.UTF8.GetBytes("""{"code":"X","public_key":"AAAA"}"""), sign: false);
        var r = await emu.SendAsync(req);
        Assert.Equal(400, r.Status);
        Assert.Equal("validation", r.ErrorCode);

        // Сертификат не тот, что в QR, — ТСД не подключается (закрепление по отпечатку).
        using var wrong = new TsdEmulator(qr.Replace(f.CertSha256, new string('0', 64)));
        await Assert.ThrowsAsync<HttpRequestException>(() => wrong.PairAsync());
    }

    // ------------------------------------------------------------------ подпись и повтор

    [Fact]
    public async Task Signature_seq_replay_and_revoke()
    {
        using var emu = await f.PairedAsync();
        Assert.True((await emu.GetAsync("/api/v1/tasks")).Ok);

        // Подменённое тело — подпись не сходится.
        using (var req = emu.BuildRequest(HttpMethod.Post, "/api/v1/device/heartbeat", Encoding.UTF8.GetBytes("{}")))
        {
            req.Content = new StringContent("""{"battery":1}""", Encoding.UTF8, "application/json");
            Assert.Equal("bad_signature", (await emu.SendAsync(req)).ErrorCode);
        }
        // Подпись другого пути.
        using (var req = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks"))
        {
            req.RequestUri = new Uri(req.RequestUri!, "/api/v1/tasks?kind=inventory");
            Assert.Equal("bad_signature", (await emu.SendAsync(req)).ErrorCode);
        }

        // Повтор того же seq — replay; seq не по порядку в окне — принимается один раз.
        var seq = emu.NextRequestSeq();
        var older = seq;
        var newer = emu.NextRequestSeq();
        using (var r1 = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks", [], newer)) Assert.True((await emu.SendAsync(r1)).Ok);
        using (var r2 = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks", [], older)) Assert.True((await emu.SendAsync(r2)).Ok);
        using (var r3 = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks", [], older)) Assert.Equal("replay", (await emu.SendAsync(r3)).ErrorCode);
        using (var r4 = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks", [], newer)) Assert.Equal("replay", (await emu.SendAsync(r4)).ErrorCode);
        // Старше окна в 64 номера — replay.
        for (var i = 0; i < 70; i++) emu.NextRequestSeq();
        Assert.True((await emu.GetAsync("/api/v1/tasks")).Ok);
        using (var r5 = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks", [], older + 1)) Assert.Equal("replay", (await emu.SendAsync(r5)).ErrorCode);
        // Без заголовков — bad_signature.
        using (var r6 = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks", [], sign: false)) Assert.Equal(401, (await emu.SendAsync(r6)).Status);

        // Неизвестное устройство.
        using (var r7 = emu.BuildRequest(HttpMethod.Get, "/api/v1/tasks"))
        {
            r7.Headers.Remove("X-Signa-Device");
            r7.Headers.Add("X-Signa-Device", Guid.NewGuid().ToString());
            Assert.Equal("device_unknown", (await emu.SendAsync(r7)).ErrorCode);
        }

        // Отключение в панели действует сразу и освобождает задание.
        var s = await f.SeedAsync(multiExecutor: false);
        Assert.True((await emu.TakeAsync(s.Task)).Ok);
        var id = await f.ScalarAsync<long>("select id from device where uuid = @u", new { u = emu.DeviceUuid });
        var revoke = await f.Panel.PostAsync(f.PanelUrl($"/devices/{id}/revoke"), new FormUrlEncodedContent([]));
        Assert.Equal(HttpStatusCode.Redirect, revoke.StatusCode);
        var denied = await emu.GetAsync("/api/v1/tasks");
        Assert.Equal(403, denied.Status);
        Assert.Equal("device_disabled", denied.ErrorCode);
        Assert.Equal("paused", await f.ScalarAsync<string>("select status from task where id = @id", new { id = s.TaskId }));
        using var other = await f.PairedAsync();
        Assert.True((await other.TakeAsync(s.Task)).Ok);
    }

    // ------------------------------------------------------------------ синхронизация

    [Fact]
    public async Task Sync_base_and_catalog_with_cursor()
    {
        using var emu = await f.PairedAsync();
        var s = await f.SeedAsync();
        var pages = await emu.SyncAsync();
        var all = pages.SelectMany(p => p.GetProperty("tasks").EnumerateArray()).ToList();
        Assert.Contains(all, t => t.GetProperty("uuid").GetGuid() == s.Task && t.GetProperty("status").GetString() == "new");
        Assert.Matches(@"^\d+-\d+$", emu.BaseCursor);
        Assert.False(pages[0].TryGetProperty("items", out _)); // справочник — отдельный поток

        // Без изменений — пусто; после изменения — только оно.
        var empty = await emu.SyncAsync();
        Assert.Empty(empty.Single().GetProperty("tasks").EnumerateArray());
        await f.ScalarAsync<int>("update task set status = 'cancelled' where id = @id", new { id = s.TaskId });
        var delta = (await emu.SyncAsync()).Single().GetProperty("tasks").EnumerateArray().ToList();
        Assert.Equal(s.Task, Assert.Single(delta).GetProperty("uuid").GetGuid());
        Assert.Equal("cancelled", delta[0].GetProperty("status").GetString());

        // Справочник порциями по 2: каждая строка ровно один раз в последнем состоянии.
        var cat = await emu.SyncAsync("catalog", limit: 2);
        Assert.True(cat.Count > 2);
        Assert.All(cat.SkipLast(1), p => Assert.True(p.GetProperty("has_more").GetBoolean()));
        var barcodes = cat.SelectMany(p => p.GetProperty("barcodes").EnumerateArray()).Select(b => b.GetProperty("value").GetString()).ToList();
        Assert.Contains(s.EanBoxA, barcodes);
        Assert.Equal(barcodes.Count, barcodes.Distinct().Count());
        var item = cat.SelectMany(p => p.GetProperty("items").EnumerateArray()).Single(i => i.GetProperty("id").GetInt64() == s.ItemA);
        Assert.StartsWith("Сок", item.GetProperty("name").GetString());
        var pkg = cat.SelectMany(p => p.GetProperty("packages").EnumerateArray()).Single(i => i.GetProperty("id").GetInt64() == s.BoxA);
        Assert.Equal("12", pkg.GetProperty("factor").GetString());

        Assert.Equal("validation", (await emu.GetAsync("/api/v1/sync?since=abc")).ErrorCode);
        Assert.Equal("validation", (await emu.GetAsync("/api/v1/sync?since=0&scope=all")).ErrorCode);
    }

    // ------------------------------------------------------------------ задания

    [Fact]
    public async Task Take_release_get_finish()
    {
        var s = await f.SeedAsync(multiExecutor: false);
        using var a = await f.PairedAsync();
        using var b = await f.PairedAsync();

        var list = await a.GetAsync("/api/v1/tasks?kind=inventory");
        var row = list.Json.EnumerateArray().Single(t => t.GetProperty("uuid").GetGuid() == s.Task);
        Assert.Equal(2, row.GetProperty("lines").GetInt32());
        Assert.False(row.TryGetProperty("plan", out _)); // слепой пересчёт

        var take = await a.TakeAsync(s.Task);
        Assert.True(take.Ok, take.Json.ToString());
        var task = take.Json;
        Assert.Equal("in_progress", task.GetProperty("status").GetString());
        Assert.Equal(2, task.GetProperty("lines").GetArrayLength());
        Assert.All(task.GetProperty("lines").EnumerateArray(), l => Assert.False(l.TryGetProperty("plan", out _)));
        Assert.False(task.GetProperty("settings").GetProperty("show_plan").GetBoolean());
        Assert.Contains(task.GetProperty("barcodes").EnumerateArray(), x => x.GetProperty("value").GetString() == s.EanBoxA);
        Assert.Equal(2, task.GetProperty("items").GetArrayLength()); // A и B
        Assert.Equal(a.Name, task.GetProperty("executors")[0].GetProperty("device").GetString());
        Assert.True((await a.TakeAsync(s.Task)).Ok); // повторно тем же ТСД — можно

        var busy = await b.TakeAsync(s.Task);
        Assert.Equal(409, busy.Status);
        Assert.Equal("task_taken", busy.ErrorCode);
        Assert.Equal(a.Name, busy.Json.GetProperty("error").GetProperty("args").GetProperty("device").GetString());

        var version = task.GetProperty("version").GetInt32();
        var same = await a.GetAsync($"/api/v1/tasks/{s.Task}?version={version}");
        Assert.True(same.Json.GetProperty("unchanged").GetBoolean());
        await f.ScalarAsync<int>("update task set version = version + 1 where id = @id", new { id = s.TaskId });
        Assert.Equal(version + 1, (await a.GetAsync($"/api/v1/tasks/{s.Task}?version={version}")).Json.GetProperty("version").GetInt32());
        Assert.Equal("not_found", (await a.GetAsync($"/api/v1/tasks/{Guid.NewGuid()}")).ErrorCode);

        var rel = await a.ReleaseAsync(s.Task);
        Assert.Equal("paused", rel.Json.GetProperty("status").GetString());
        Assert.True((await b.TakeAsync(s.Task)).Ok);

        b.Scan(s.Task, s.EanA);
        await b.FlushAsync();
        var finishUuid = Guid.NewGuid();
        var fin = await b.FinishAsync(s.Task, finishUuid, [s.LineB]);
        Assert.True(fin.Ok, fin.Json.ToString());
        Assert.Equal("finished", fin.Json.GetProperty("status").GetString());
        Assert.Equal(1m, fin.Json.GetProperty("lines").EnumerateArray().Single(l => l.GetProperty("line").GetInt64() == s.LineA).Dec("fact"));
        var fin2 = await b.FinishAsync(s.Task, finishUuid, [s.LineB]);
        Assert.Equal(fin.Json.ToString(), fin2.Json.ToString()); // повтор — тот же ответ
        Assert.Equal("task_closed", (await b.FinishAsync(s.Task, Guid.NewGuid())).ErrorCode);
        Assert.Equal("task_closed", (await a.TakeAsync(s.Task)).ErrorCode);
        Assert.Equal(1L, await f.ScalarAsync<long>("select count(*) from outbox where uuid = @u and target = 'excel'", new { u = finishUuid }));
        Assert.Equal(1L, await f.ScalarAsync<long>("select count(*) from task_line where task_id = @t and confirmed_at is not null", new { t = s.TaskId }));
        Assert.Equal(0L, await f.ScalarAsync<long>("select count(*) from task_executor where task_id = @t and released_at is null", new { t = s.TaskId }));

        // Скан, пришедший после завершения (ТСД был без сети), не теряется: сохранён и отклонён с причиной.
        a.Scan(s.Task, s.EanA);
        var late = (await a.FlushAsync()).Single();
        Assert.Equal(["task_closed"], late.Json.RejectedCodes());
        Assert.Equal(1m, await f.FactAsync(s.LineA));
        Assert.Equal(1L, await f.ScalarAsync<long>("select count(*) from scan_event where task_id = @t and reject->>'code' = 'task_closed'", new { t = s.TaskId }));
    }

    // ------------------------------------------------------------------ сканы

    [Fact]
    public async Task Scan_batch_facts_packages_foreign_items_and_idempotent_retry()
    {
        var s = await f.SeedAsync();
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        emu.Scan(s.Task, s.EanA);
        emu.Scan(s.Task, s.EanA, qty: 2);
        emu.Scan(s.Task, s.EanBoxA); // короб × 12 → в строку штук
        emu.Scan(s.Task, s.EanC); // товар не из задания → новая строка
        emu.Scan(s.Task, "https://bahor.uz/promo", "qr");
        emu.Scan(s.Task, "4780000000000"); // неверная контрольная цифра
        var unknown = NextUnknownEan();
        var unknownUuid = emu.Scan(s.Task, unknown); // нет в справочнике → «без товара»
        emu.Scan(s.Task, unknown);

        var replies = await emu.FlushAsync(resend: true);
        var r = Assert.Single(replies);
        Assert.True(r.Ok, r.Json.ToString());
        var j = r.Json;
        Assert.Equal(8, j.GetProperty("accepted_to_seq").GetInt64());
        Assert.Equal(15m, j.FactOf(s.LineA));
        var lineC = await f.ScalarAsync<long>("select id from task_line where task_id = @t and item_id = @i", new { t = s.TaskId, i = s.ItemC });
        Assert.Equal(1m, j.FactOf(lineC));
        Assert.Equal(3, await f.ScalarAsync<int>("select line_no from task_line where id = @lineC", new { lineC }));
        Assert.Null(await f.ScalarAsync<decimal?>("select plan from task_line where id = @lineC", new { lineC }));
        var rej = j.GetProperty("rejected").EnumerateArray().ToList();
        Assert.Equal(["code.qr", "code.check_digit"], rej.Select(x => x.GetProperty("message_key").GetString()));
        Assert.All(rej, x => Assert.Equal("validation", x.GetProperty("code").GetString()));
        Assert.Contains(unknownUuid, j.GetProperty("without_item").EnumerateArray().Select(x => x.GetGuid()));
        Assert.Equal(s.Task, j.GetProperty("tasks")[0].GetProperty("uuid").GetGuid());
        Assert.Equal(1, j.GetProperty("task_version").GetInt32());

        // Отправлено дважды — сохранено один раз; факты не удвоились.
        Assert.Equal(8L, await f.ScalarAsync<long>("select count(*) from scan_event where task_id = @t", new { t = s.TaskId }));
        Assert.Equal(15m, await f.FactAsync(s.LineA));
        Assert.Equal(2, await f.ScalarAsync<int>("select scan_count from unknown_barcode where task_id = @t and value = @unknown", new { t = s.TaskId, unknown }));
        Assert.Equal(12m, await f.ScalarAsync<decimal>("select qty from scan_event where task_id = @t and package_id = @p", new { t = s.TaskId, p = s.BoxA }));
    }

    [Fact]
    public async Task Retry_of_same_batch_returns_same_answer()
    {
        var s = await f.SeedAsync();
        using var emu = await f.PairedAsync();
        var events = new JsonArray();
        for (var i = 1; i <= 5; i++)
            events.Add(new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["seq"] = i, ["kind"] = "scan", ["task"] = s.Task.ToString(), ["raw"] = i == 3 ? "www.x.uz" : s.EanA });
        var body = new JsonObject { ["events"] = events };
        var first = await emu.PostAsync("/api/v1/scans", body);
        var second = await emu.PostAsync("/api/v1/scans", body.DeepClone());
        Assert.True(first.Ok, first.Json.ToString());
        Assert.Equal(first.Json.ToString(), second.Json.ToString());
        Assert.Equal(4m, first.Json.FactOf(s.LineA));

        // Тот же seq с другим uuid (ошибка клиента) — не сохраняется, причина duplicate.
        var bad = new JsonObject { ["events"] = new JsonArray(new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["seq"] = 2, ["kind"] = "scan", ["raw"] = s.EanA }) };
        Assert.Equal(["duplicate"], (await emu.PostAsync("/api/v1/scans", bad)).Json.RejectedCodes());

        // Нарушения формы пачки — 400 целиком.
        var unordered = new JsonObject { ["events"] = new JsonArray(
            new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["seq"] = 10, ["kind"] = "scan", ["raw"] = s.EanA },
            new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["seq"] = 9, ["kind"] = "scan", ["raw"] = s.EanA }) };
        Assert.Equal("validation", (await emu.PostAsync("/api/v1/scans", unordered)).ErrorCode);
        var big = new JsonArray();
        for (var i = 0; i < 501; i++) big.Add(new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["seq"] = 100 + i, ["kind"] = "scan", ["raw"] = s.EanA });
        Assert.Equal("validation", (await emu.PostAsync("/api/v1/scans", new JsonObject { ["events"] = big })).ErrorCode);
        Assert.Equal("validation", (await emu.PostAsync("/api/v1/scans", new JsonObject { ["events"] = new JsonArray() })).ErrorCode);
    }

    [Fact]
    public async Task Marking_key_is_gtin_and_serial_not_raw_string()
    {
        var s = await f.SeedAsync();
        using var a = await f.PairedAsync();
        using var b = await f.PairedAsync();
        // Ключ пачки — GTIN + серийный номер: та же пачка без GS (37 знаков, GS восстанавливается), с ведущим GS (ML Kit),
        // с текстовым <GS> и с другим крипто-хвостом — повтор; raw хранится как пришёл.
        var withGs = $"010{s.EanB}21ABCDEFGHJKLMN\u001D93AbCd";
        a.Scan(s.Task, withGs, "datamatrix");
        Assert.Empty((await a.FlushAsync()).Single().Json.RejectedCodes());
        var noGs = withGs.Replace("\u001D", "");
        var same = new[] { noGs, "\u001D" + withGs, withGs.Replace("\u001D", "<GS>"), $"010{s.EanB}21ABCDEFGHJKLMN\u001D93ZzZz" };
        var sameUuids = same.Select(x => b.Scan(s.Task, x, "datamatrix")).ToList();
        Assert.Equal(["marking_duplicate", "marking_duplicate", "marking_duplicate", "marking_duplicate"],
            (await b.FlushAsync()).Single().Json.RejectedCodes());
        Assert.Equal(noGs, await f.ScalarAsync<string>("select raw from scan_event where uuid = @u", new { u = sameUuids[0] }));
        Assert.Equal($"0{s.EanB}\u001DABCDEFGHJKLMN",
            await f.ScalarAsync<string>("select e.marking_key from scan_event e join scan_event g on g.task_id = e.task_id where g.uuid = @u and e.raw = @withGs",
                new { u = sameUuids[0], withGs }));
        // Другой серийный номер того же товара — другая пачка.
        a.Scan(s.Task, $"010{s.EanB}21ABCDEFGHJKLMP\u001D93AbCd", "datamatrix");
        Assert.Empty((await a.FlushAsync()).Single().Json.RejectedCodes());
        Assert.Equal(2m, await f.FactAsync(s.LineB));
    }

    [Fact]
    public async Task Marking_code_once_per_task_and_undo_rules()
    {
        var s = await f.SeedAsync();
        using var a = await f.PairedAsync();
        using var b = await f.PairedAsync();
        var km = ApiFixture.Marking(s, "SERIAL001");

        var scanA = a.Scan(s.Task, km, "datamatrix");
        var r1 = (await a.FlushAsync()).Single().Json;
        Assert.Empty(r1.RejectedCodes());
        Assert.Equal(1m, r1.FactOf(s.LineB));
        Assert.Equal(km, await f.ScalarAsync<string>("select marking_code from scan_event where uuid = @scanA", new { scanA }));

        // Тот же код с другого ТСД — отказ с именем ТСД, где он уже отсканирован.
        b.Scan(s.Task, km, "datamatrix");
        var r2 = (await b.FlushAsync()).Single().Json;
        var rej = Assert.Single(r2.GetProperty("rejected").EnumerateArray());
        Assert.Equal("marking_duplicate", rej.GetProperty("code").GetString());
        Assert.Equal("err.marking_duplicate", rej.GetProperty("message_key").GetString());
        Assert.Equal(a.Name, rej.GetProperty("args").GetProperty("device").GetString());
        // И дважды в одной пачке.
        a.Scan(s.Task, ApiFixture.Marking(s, "SERIAL002"), "datamatrix");
        a.Scan(s.Task, ApiFixture.Marking(s, "SERIAL002"), "datamatrix");
        Assert.Equal(["marking_duplicate"], (await a.FlushAsync()).Single().Json.RejectedCodes());
        Assert.Equal(2m, await f.FactAsync(s.LineB));


        // Отмена: чужой скан — нельзя; свой — можно один раз; после отмены пачку можно отсканировать снова (другим ТСД).
        b.Undo(scanA, s.Task);
        Assert.Equal(["undo_foreign"], (await b.FlushAsync()).Single().Json.RejectedCodes());
        a.Undo(scanA, s.Task);
        a.Undo(scanA, s.Task);
        a.Undo(Guid.NewGuid(), s.Task);
        var ru = (await a.FlushAsync()).Single().Json;
        Assert.Equal(["undo_already", "undo_not_found"], ru.RejectedCodes());
        Assert.Equal(1m, ru.FactOf(s.LineB));
        b.Scan(s.Task, km, "datamatrix");
        Assert.Empty((await b.FlushAsync()).Single().Json.RejectedCodes());
        Assert.Equal(2m, await f.FactAsync(s.LineB));

        // Скан и его отмена в одной пачке; отмена отмены — нельзя.
        var x = a.Scan(s.Task, s.EanA);
        var undoX = a.Undo(x, s.Task);
        a.Undo(undoX, s.Task);
        var rx = (await a.FlushAsync()).Single().Json;
        Assert.Equal(["undo_invalid"], rx.RejectedCodes());
        Assert.Equal(0m, rx.FactOf(s.LineA));

        // Отмена скана «без товара» уменьшает счётчик и убирает код из списка.
        var u = NextUnknownEan();
        var unk = a.Scan(s.Task, u);
        await a.FlushAsync();
        Assert.Equal(1L, await f.ScalarAsync<long>("select count(*) from unknown_barcode where value = @u", new { u }));
        a.Undo(unk, s.Task);
        await a.FlushAsync();
        Assert.Equal(0L, await f.ScalarAsync<long>("select count(*) from unknown_barcode where value = @u", new { u }));
    }

    [Fact]
    public async Task Set_qty_and_reset_line_by_any_user()
    {
        // Настройки по умолчанию (ADR-0009): «Задать количество» и «Обнулить строку» — любой пользователь.
        var s = await f.SeedAsync();
        var picker = await f.UserAsync("picker");
        using var emu = await f.PairedAsync();
        await emu.SyncAsync();
        emu.Scan(s.Task, s.EanA, user: picker);
        emu.Scan(s.Task, s.EanA, user: picker);
        var set = emu.SetQty(s.Task, s.LineA, 7, picker);
        emu.Scan(s.Task, s.EanA, user: picker);
        emu.Scan(s.Task, s.EanB, user: picker);
        emu.ResetLine(s.Task, s.LineB, picker); // обнулить может и кладовщик
        var r = (await emu.FlushAsync()).Single().Json;
        Assert.Empty(r.RejectedCodes());
        Assert.Equal(8m, r.FactOf(s.LineA)); // правка 7 + скан после неё
        Assert.Equal(0m, r.FactOf(s.LineB));

        emu.Undo(set, s.Task); // отмена правки — снова сумма сканов
        Assert.Equal(3m, (await emu.FlushAsync()).Single().Json.FactOf(s.LineA));
        emu.ResetLine(s.Task, s.LineA, picker);
        emu.Scan(s.Task, s.EanA);
        Assert.Equal(1m, (await emu.FlushAsync()).Single().Json.FactOf(s.LineA));
        emu.SetQty(s.Task, s.LineB + 100_000, 1, picker);
        Assert.Equal(["not_found"], (await emu.FlushAsync()).Single().Json.RejectedCodes());
        Assert.Equal(picker, await f.ScalarAsync<Guid>(
            "select u.uuid from scan_event e join app_user u on u.id = e.user_id where e.kind = 'set_qty' and e.line_id = @l and e.reject is null", new { l = s.LineA }));
    }

    [Fact]
    public async Task Device_time_is_stored_in_utc_with_device_offset_and_server_time()
    {
        var s = await f.SeedAsync();
        // ТСД из России: пояс +03:00, часы при этом идут верно.
        using var emu = await f.PairedAsync(TimeSpan.FromHours(3));
        var before = DateTime.UtcNow;
        var id = emu.Scan(s.Task, s.EanA);
        await emu.FlushAsync();
        await using var c = await f.Ds.OpenConnectionAsync();
        var row = await c.QuerySingleAsync<(DateTime DeviceTime, short Offset, DateTime Received)>(
            "select device_time, device_tz_offset, received_at from scan_event where uuid = @id", new { id });
        Assert.Equal(180, row.Offset);
        Assert.Equal(DateTimeKind.Utc, row.DeviceTime.Kind);
        Assert.InRange(row.DeviceTime, before.AddSeconds(-5), DateTime.UtcNow.AddSeconds(5));
        Assert.InRange(row.Received, before.AddSeconds(-5), DateTime.UtcNow.AddSeconds(5));

        // Время без смещения считается UTC.
        var ev = new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["seq"] = 1000, ["kind"] = "scan", ["raw"] = s.EanA, ["task"] = s.Task.ToString(), ["t"] = "2026-12-21T09:15:02.120" };
        Assert.True((await emu.PostAsync("/api/v1/scans", new JsonObject { ["events"] = new JsonArray(ev) })).Ok);
        Assert.Equal(new DateTime(2026, 12, 21, 9, 15, 2, 120, DateTimeKind.Utc),
            await c.ExecuteScalarAsync<DateTime>("select device_time from scan_event where device_seq = 1000 and device_id = (select id from device where uuid = @u)", new { u = emu.DeviceUuid }));
    }

    // ------------------------------------------------------------------ сбор ШК

    [Fact]
    public async Task First_steps_page_leads_from_user_to_paired_device()
    {
        async Task<string> Page(string p) => await f.Panel.GetStringAsync(f.PanelUrl(p));
        var name = "Шаг " + Guid.NewGuid().ToString("N")[..6];
        var req = new HttpRequestMessage(HttpMethod.Post, f.PanelUrl("/users/save"))
        {
            Content = new FormUrlEncodedContent(new Dictionary<string, string>
            {
                ["next"] = "setup", ["name"] = name, ["role"] = "picker", ["lang"] = "ru", ["active"] = "1", ["pin"] = Random.Shared.Next(100_000, 999_999).ToString(),
            }),
        };
        req.Headers.Add("Origin", f.PanelUrl(""));
        var saved = await f.Panel.SendAsync(req);
        Assert.Equal("/setup", saved.Headers.Location?.ToString());
        using var emu = await f.PairedAsync();
        var html = await Page("/setup");
        Assert.Equal(5, html.Split("<details class=\"step").Length - 1);
        Assert.True(html.Split("class=\"step done\"").Length - 1 >= 3); // кладовщик, приложение, подключение
        Assert.DoesNotContain("setup.", html); // все тексты есть в словаре
        Assert.DoesNotContain("class=\"btn\" href=\"/setup\"", await Page("/")); // готово — «Главная» не напоминает
    }

    [Fact]
    public async Task Collection_document_lookup_search_and_bind()
    {
        var s = await f.SeedAsync();
        using var emu = await f.PairedAsync();
        var doc = Guid.NewGuid();
        var created = await emu.PostAsync("/api/v1/collections", new JsonObject { ["uuid"] = doc.ToString() });
        Assert.True(created.Ok, created.Json.ToString());
        Assert.Equal("collect", created.Json.GetProperty("kind").GetString());
        Assert.Equal("in_progress", created.Json.GetProperty("status").GetString());
        var again = await emu.PostAsync("/api/v1/collections", new JsonObject { ["uuid"] = doc.ToString() });
        Assert.Equal(created.Json.GetProperty("number").GetString(), again.Json.GetProperty("number").GetString());
        Assert.Contains((await emu.GetAsync("/api/v1/tasks?kind=collect")).Json.EnumerateArray(), t => t.GetProperty("uuid").GetGuid() == doc);
        Assert.Equal("validation", (await emu.PostAsync("/api/v1/collections", new JsonObject { ["uuid"] = s.Task.ToString() })).ErrorCode);

        // Известный код — товар; неизвестный — «без товара» (общий список Штрихкоды.xlsx); ссылка — отказ.
        var u = NextUnknownEan();
        emu.Scan(doc, s.EanA);
        var unk = emu.Scan(doc, u);
        emu.Scan(doc, "http://t.me/shop", "qr");
        var r = (await emu.FlushAsync()).Single().Json;
        Assert.Equal(["validation"], r.RejectedCodes());
        Assert.Equal([unk], r.GetProperty("without_item").EnumerateArray().Select(x => x.GetGuid()));
        Assert.Empty(r.GetProperty("facts").EnumerateArray());
        Assert.Equal(1L, await f.ScalarAsync<long>("select count(*) from unknown_barcode where value = @u and task_id is null", new { u }));

        var look = await emu.GetAsync($"/api/v1/barcodes/{s.EanBoxA}");
        Assert.Equal(s.ItemA, look.Json.GetProperty("item").GetProperty("id").GetInt64());
        Assert.Equal("12", look.Json.GetProperty("package").GetProperty("factor").GetString());
        Assert.Equal("not_found", (await emu.GetAsync($"/api/v1/barcodes/{u}")).ErrorCode);
        Assert.Equal("code.url", (await emu.GetAsync("/api/v1/barcodes/www.example.com")).Json.GetProperty("error").GetProperty("message_key").GetString());

        var found = await emu.GetAsync("/api/v1/items?q=" + Uri.EscapeDataString("сок bahor"));
        Assert.Contains(found.Json.EnumerateArray(), i => i.GetProperty("id").GetInt64() == s.ItemA);
        Assert.Equal("validation", (await emu.GetAsync("/api/v1/items?q=a")).ErrorCode);

        // Привязка: идемпотентна по uuid; код другого товара — barcode_taken; код маркировки — привязывается GTIN.
        var bind = new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["value"] = u, ["item"] = s.ItemC };
        var b1 = await emu.PostAsync("/api/v1/barcodes", bind);
        Assert.Equal("bound", b1.Json.GetProperty("status").GetString());
        Assert.Equal("bound", (await emu.PostAsync("/api/v1/barcodes", bind.DeepClone())).Json.GetProperty("status").GetString());
        Assert.Equal("exists", (await emu.PostAsync("/api/v1/barcodes", new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["value"] = u, ["item"] = s.ItemC })).Json.GetProperty("status").GetString());
        var taken = await emu.PostAsync("/api/v1/barcodes", new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["value"] = s.EanA, ["item"] = s.ItemC });
        Assert.Equal(409, taken.Status);
        Assert.Equal("barcode_taken", taken.ErrorCode);
        Assert.Equal(s.ItemC, await f.ScalarAsync<long>("select item_id from unknown_barcode where value = @u", new { u }));
        Assert.Equal("tsd", await f.ScalarAsync<string>("select source from barcode where value = @u", new { u }));
        var gtin = NextUnknownEan();
        var km = $"010{gtin}21XYZ\u001D93AAAA";
        var bk = await emu.PostAsync("/api/v1/barcodes", new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["value"] = km, ["code_type"] = "datamatrix", ["item"] = s.ItemC });
        Assert.Equal(gtin, bk.Json.GetProperty("value").GetString());
        Assert.Equal("not_found", (await emu.PostAsync("/api/v1/barcodes", new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["value"] = NextUnknownEan(), ["item"] = 99_999_999 })).ErrorCode);

        // После привязки тот же код в сборе уже с товаром; количество введено после скана.
        emu.Scan(doc, u, qty: 5);
        var free = NextUnknownEan();
        emu.Undo(emu.Scan(doc, free, qty: 7), doc);
        emu.Scan(doc, free, qty: 3);
        Assert.Empty((await emu.FlushAsync()).Single().Json.RejectedCodes());
        var fin = await emu.FinishAsync(doc, Guid.NewGuid());
        Assert.Equal("finished", fin.Json.GetProperty("status").GetString());

        // Excel из панели: «Итог» сбора — штрихкод, товар, количество; без товара — в конце; отменённый скан не считается.
        var id = await f.ScalarAsync<long>("select id from task where uuid = @doc", new { doc });
        var book = Xlsx.Read(await f.Panel.GetByteArrayAsync(f.PanelUrl($"/tasks/{id}/result")));
        var sum = book["Итог"].Skip(1).ToList();
        Assert.Equal([(s.EanA, "1"), (u, "6"), (free, "3")], sum.Select(x => (x[4]!, x[5]!)));
        Assert.True(!string.IsNullOrEmpty(sum[1][0]) && string.IsNullOrEmpty(sum[2][0]));
        Assert.Equal("Без товара", sum[2][6]);
    }

    // ------------------------------------------------------------------ устройство и панель

    [Fact]
    public async Task Heartbeat_diagnostics_and_devices_page()
    {
        using var emu = await f.PairedAsync(TimeSpan.FromHours(3));
        emu.ClockError = TimeSpan.FromHours(-2); // часы отстают на 2 часа
        var hb = await emu.HeartbeatAsync("camera: no permission");
        Assert.True(hb.Ok, hb.Json.ToString());
        Assert.InRange(hb.Json.GetProperty("clock_skew_ms").GetInt64(), 7_100_000, 7_300_000);
        var diag = await emu.PostAsync("/api/v1/device/diagnostics", new JsonObject
        {
            ["entries"] = new JsonArray(
                new JsonObject { ["t"] = "2026-12-21T10:00:00+03:00", ["kind"] = "scanner", ["data"] = new JsonObject { ["action"] = "android.intent.ACTION_DECODE_DATA", ["extras"] = "barcode_string" } },
                new JsonObject { ["kind"] = "error", ["data"] = "ML Kit crashed" }),
        });
        Assert.Equal(2, diag.Json.GetProperty("accepted").GetInt32());
        Assert.Equal(2L, await f.ScalarAsync<long>("select count(*) from device_log where device_id = (select id from device where uuid = @u)", new { u = emu.DeviceUuid }));

        var page = await f.Panel.GetStringAsync(f.PanelUrl("/devices"));
        Assert.Contains(emu.Name!, page);
        Assert.Contains("0.0.0-emu", page);
        Assert.Contains("Часы ТСД расходятся", page);
        Assert.Contains("Europe/Moscow +03:00", page);
        Assert.Contains("ML Kit crashed", page);
        Assert.Contains("Asia/Tashkent", page);
        Assert.Contains("TSDni ulash", await f.Panel.GetStringAsync(f.PanelUrl("/devices?lang=uz")));
        Assert.Contains("Pair a terminal", await f.Panel.GetStringAsync(f.PanelUrl("/devices?lang=en")));

        var pair = await f.Panel.PostAsync(f.PanelUrl("/devices/pair"), new FormUrlEncodedContent([]));
        var html = await pair.Content.ReadAsStringAsync();
        Assert.Equal(HttpStatusCode.OK, pair.StatusCode);
        Assert.Contains("<svg", html);
        Assert.Contains("Код для ручного ввода", html);
        Assert.Contains($"fp={f.CertSha256}", html); // текст QR для эмулятора
        var foreign = new HttpRequestMessage(HttpMethod.Post, f.PanelUrl("/devices/pair")) { Content = new FormUrlEncodedContent([]) };
        foreign.Headers.Add("Origin", "http://evil.example");
        Assert.Equal(HttpStatusCode.Forbidden, (await f.Panel.SendAsync(foreign)).StatusCode);
    }

    [Fact]
    public async Task Warehouse_timezone_setting_in_panel()
    {
        var page = await f.Panel.GetStringAsync(f.PanelUrl("/settings"));
        Assert.Contains("value=\"Asia/Tashkent\"", page);
        var bad = await f.Panel.PostAsync(f.PanelUrl("/settings/timezone"), new FormUrlEncodedContent([new("tz", "Mars/Olympus")]));
        Assert.Contains("Неизвестный часовой пояс", await bad.Content.ReadAsStringAsync());
        var ok = await f.Panel.PostAsync(f.PanelUrl("/settings/timezone"), new FormUrlEncodedContent([new("tz", "Asia/Samarkand")]));
        Assert.Contains("Сохранено", await ok.Content.ReadAsStringAsync());
        Assert.Equal("\"Asia/Samarkand\"", await f.ScalarAsync<string>("select value::text from setting where key = 'warehouse.timezone'"));
        using var emu = await f.PairedAsync();
        var settings = (await emu.SyncAsync()).SelectMany(p => p.GetProperty("settings").EnumerateArray());
        Assert.Contains(settings, x => x.GetProperty("value").ValueKind == JsonValueKind.String && x.GetProperty("value").GetString() == "Asia/Samarkand");
        await f.Panel.PostAsync(f.PanelUrl("/settings/timezone"), new FormUrlEncodedContent([new("tz", "Asia/Tashkent")]));
    }

    // ------------------------------------------------------------------ без сети, несколько ТСД, курсор

    [Fact]
    public async Task Offline_queue_is_sent_after_reconnect_without_loss_or_duplicates()
    {
        var s = await f.SeedAsync();
        using var emu = await f.PairedAsync();
        await emu.TakeAsync(s.Task);
        emu.Offline = true;
        for (var i = 0; i < 1200; i++) emu.Scan(s.Task, i % 3 == 0 ? s.EanBoxA : s.EanA);
        await Assert.ThrowsAsync<HttpRequestException>(() => emu.FlushAsync());
        Assert.Equal(1200, emu.Unsent);
        emu.Offline = false;
        var replies = await emu.FlushAsync(resend: true);
        Assert.Equal(3, replies.Count); // 500 + 500 + 200
        Assert.Equal(0, emu.Unsent);
        Assert.Equal(400 * 12 + 800, await f.FactAsync(s.LineA));
        Assert.Equal(1200L, await f.ScalarAsync<long>("select count(*) from scan_event where task_id = @t", new { t = s.TaskId }));
    }

    [Fact]
    public async Task Concurrent_devices_on_one_task_count_exactly()
    {
        var s = await f.SeedAsync();
        const int devices = 4, perDevice = 300;
        var emus = new List<TsdEmulator>();
        for (var i = 0; i < devices; i++) emus.Add(await f.PairedAsync());
        try
        {
            foreach (var e in emus) Assert.True((await e.TakeAsync(s.Task)).Ok);
            // Каждый ТСД: штуки, короба и коды маркировки; 50 кодов маркировки — общие для всех ТСД (спорные).
            for (var d = 0; d < devices; d++)
            for (var i = 0; i < perDevice; i++)
            {
                if (i % 6 == 0) emus[d].Scan(s.Task, ApiFixture.Marking(s, $"SHARED{i / 6:D3}"), "datamatrix");
                else if (i % 6 == 1) emus[d].Scan(s.Task, ApiFixture.Marking(s, $"D{d}N{i:D4}"), "datamatrix");
                else if (i % 6 == 2) emus[d].Scan(s.Task, s.EanBoxA);
                else emus[d].Scan(s.Task, s.EanA);
            }
            var replies = await Task.WhenAll(emus.Select(e => e.FlushAsync(batchSize: 40, resend: true)));
            Assert.All(replies.SelectMany(x => x), r => Assert.True(r.Ok, r.Json.ToString()));
            Assert.All(emus, e => Assert.Equal(0, e.Unsent));

            var perDev = perDevice / 6;
            Assert.Equal(devices * perDev * (12 + 3), await f.FactAsync(s.LineA));
            Assert.Equal(perDev + devices * perDev, await f.FactAsync(s.LineB)); // спорные — один раз, свои — все
            Assert.Equal((long)devices * perDevice, await f.ScalarAsync<long>("select count(*) from scan_event where task_id = @t", new { t = s.TaskId }));
            Assert.Equal((long)(devices - 1) * perDev,
                await f.ScalarAsync<long>("select count(*) from scan_event where task_id = @t and reject->>'code' = 'marking_duplicate'", new { t = s.TaskId }));
            Assert.Equal(2L, await f.ScalarAsync<long>("select count(*) from task_line where task_id = @t", new { t = s.TaskId }));
        }
        finally
        {
            foreach (var e in emus) e.Dispose();
        }
    }

    [Fact]
    public async Task Concurrent_new_item_lines_are_created_once()
    {
        var s = await f.SeedAsync();
        var emus = new List<TsdEmulator>();
        for (var i = 0; i < 3; i++) emus.Add(await f.PairedAsync());
        try
        {
            for (var round = 0; round < 5; round++)
            {
                foreach (var e in emus) e.Scan(s.Task, s.EanC);
                var replies = await Task.WhenAll(emus.Select(e => e.FlushAsync()));
                Assert.All(replies.SelectMany(x => x), r => Assert.True(r.Ok, r.Json.ToString()));
            }
            Assert.Equal(1L, await f.ScalarAsync<long>("select count(*) from task_line where task_id = @t and item_id = @i", new { t = s.TaskId, i = s.ItemC }));
            Assert.Equal(15m, await f.ScalarAsync<decimal>("select fact from task_line where task_id = @t and item_id = @i", new { t = s.TaskId, i = s.ItemC }));
        }
        finally
        {
            foreach (var e in emus) e.Dispose();
        }
    }

    /// <summary>
    /// Курсор без пропусков, пока идут сканы и изменения: ТСД A синхронизируется маленькими порциями, пока ТСД B создаёт
    /// документы сбора, берёт и завершает задания, привязывает штрихкоды и шлёт сканы. После остановки — каждое изменение
    /// у A в последнем состоянии.
    /// </summary>
    [Fact]
    public async Task Sync_cursor_does_not_skip_changes_made_during_sync()
    {
        using var reader = await f.PairedAsync();
        using var writer = await f.PairedAsync();
        using var scanner = await f.PairedAsync();
        await reader.SyncAsync();
        await reader.SyncAsync("catalog");
        var s = await f.SeedAsync();

        var tasks = new Dictionary<Guid, string>();
        var barcodes = new Dictionary<string, long>();
        var seenTasks = new Dictionary<Guid, string>();
        var seenBarcodes = new Dictionary<string, long>();
        using var stop = new CancellationTokenSource();

        var write = Task.Run(async () =>
        {
            for (var i = 0; i < 25; i++)
            {
                var doc = Guid.NewGuid();
                Assert.True((await writer.PostAsync("/api/v1/collections", new JsonObject { ["uuid"] = doc.ToString() })).Ok);
                lock (tasks) tasks[doc] = "in_progress";
                var v = NextUnknownEan();
                Assert.True((await writer.PostAsync("/api/v1/barcodes", new JsonObject { ["uuid"] = Guid.NewGuid().ToString(), ["value"] = v, ["item"] = s.ItemC })).Ok);
                lock (barcodes) barcodes[v] = s.ItemC;
                if (i % 2 == 0)
                {
                    Assert.True((await writer.FinishAsync(doc, Guid.NewGuid())).Ok);
                    lock (tasks) tasks[doc] = "finished";
                }
            }
        });
        var scan = Task.Run(async () =>
        {
            while (!write.IsCompleted)
            {
                for (var k = 0; k < 20; k++) scanner.Scan(s.Task, k % 2 == 0 ? s.EanA : NextUnknownEan());
                Assert.All(await scanner.FlushAsync(), r => Assert.True(r.Ok, r.Json.ToString()));
            }
        });
        var read = Task.Run(async () =>
        {
            while (!stop.IsCancellationRequested)
            {
                Collect(await reader.SyncAsync(limit: 3), await reader.SyncAsync("catalog", limit: 3));
                await Task.Delay(5);
            }
        });
        await Task.WhenAll(write, scan);
        await stop.CancelAsync();
        await read;
        Collect(await reader.SyncAsync(limit: 3), await reader.SyncAsync("catalog", limit: 3));

        foreach (var (uuid, status) in tasks) Assert.Equal(status, seenTasks.GetValueOrDefault(uuid));
        foreach (var (value, item) in barcodes) Assert.Equal(item, seenBarcodes.GetValueOrDefault(value));
        Assert.Equal("new", seenTasks[s.Task]); // сканы статус не меняют (его меняет take)
        return;

        void Collect(List<JsonElement> basePages, List<JsonElement> catPages)
        {
            foreach (var t in basePages.SelectMany(p => p.GetProperty("tasks").EnumerateArray()))
                seenTasks[t.GetProperty("uuid").GetGuid()] = t.GetProperty("status").GetString()!;
            foreach (var b in catPages.SelectMany(p => p.GetProperty("barcodes").EnumerateArray()))
                seenBarcodes[b.GetProperty("value").GetString()!] = b.GetProperty("item").GetInt64();
        }
    }

    private static string NextUnknownEan() => ApiFixture.NextEan();
}
