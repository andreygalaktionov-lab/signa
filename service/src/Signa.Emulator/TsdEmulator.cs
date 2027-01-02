using System.Globalization;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Signa.Emulator;

/// <summary>Ответ службы: код HTTP и JSON.</summary>
public sealed record ApiReply(int Status, JsonElement Json)
{
    public bool Ok => Status is >= 200 and < 300;
    public string? ErrorCode => !Ok && Json.ValueKind == JsonValueKind.Object && Json.TryGetProperty("error", out var e) ? e.GetProperty("code").GetString() : null;
}

/// <summary>
/// Эмулятор ТСД по contracts/tsd-api-v1.md — как будет вести себя приложение (этап 4): ключ P-256 (на ТСД — Android
/// Keystore), подпись каждого запроса, монотонный seq, закрепление сертификата по отпечатку из QR, очередь сканов с
/// отправкой пачками и повтором, курсоры синхронизации, режим «нет сети». Не зависит от кода службы.
/// </summary>
public sealed class TsdEmulator : IDisposable
{
    private readonly ECDsa _key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
    private readonly HttpClient _http;
    private readonly List<string> _hosts;
    private readonly string _code;
    private long _requestSeq;
    private long _eventSeq;
    private readonly object _queueLock = new();
    private readonly List<JsonObject> _queue = [];

    public string Fingerprint { get; }
    public string Host { get; private set; }
    public Guid DeviceUuid { get; private set; }
    public string? Name { get; private set; }
    public string Model { get; init; } = "Emulator DT40";
    public string AppVersion { get; init; } = "0.0.0-emu";

    /// <summary>Смещение часового пояса ТСД (терминал, привезённый из Москвы, — +03:00 при складе в Ташкенте +05:00).</summary>
    public TimeSpan ClockOffset { get; set; } = TimeSpan.FromHours(5);

    /// <summary>Ошибка хода часов ТСД (часы спешат/отстают).</summary>
    public TimeSpan ClockError { get; set; } = TimeSpan.Zero;

    /// <summary>Нет сети: запросы падают, не доходя до службы; сканы копятся в очереди.</summary>
    public bool Offline { get; set; }

    public string BaseCursor { get; private set; } = "0";
    public string CatalogCursor { get; private set; } = "0";

    public int Unsent { get { lock (_queueLock) return _queue.Count; } }

    /// <summary>QR подключения: signa://pair?v=1&amp;h=host:port[,host:port]&amp;c=код&amp;fp=sha256.</summary>
    public TsdEmulator(string qr, TimeSpan? timeout = null)
    {
        var uri = new Uri(qr);
        if (uri.Scheme != "signa" || uri.Host != "pair") throw new ArgumentException("not a Signa pairing QR", nameof(qr));
        var q = uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries)
            .Select(p => p.Split('=', 2)).ToDictionary(p => p[0], p => Uri.UnescapeDataString(p.Length > 1 ? p[1] : ""));
        _hosts = q["h"].Split(',', StringSplitOptions.RemoveEmptyEntries).ToList();
        _code = q["c"];
        Fingerprint = q["fp"].ToLowerInvariant();
        Host = _hosts[0];
        var handler = new SocketsHttpHandler
        {
            PooledConnectionLifetime = TimeSpan.FromMinutes(5),
            SslOptions =
            {
                // Закрепление: принимается только сертификат с отпечатком из QR (ADR-0005), имя и цепочка не проверяются.
                RemoteCertificateValidationCallback = (_, cert, _, _) =>
                    cert != null && Convert.ToHexStringLower(SHA256.HashData(cert.GetRawCertData())) == Fingerprint,
            },
        };
        _http = new HttpClient(handler) { Timeout = timeout ?? TimeSpan.FromSeconds(30) };
    }

    public void Dispose()
    {
        _http.Dispose();
        _key.Dispose();
    }

    private string Now() => DateTimeOffset.UtcNow.Add(ClockError).ToOffset(ClockOffset).ToString("yyyy-MM-ddTHH:mm:ss.fffzzz", CultureInfo.InvariantCulture);

    // ------------------------------------------------------------------ подключение

    public async Task<ApiReply> PairAsync(CancellationToken ct = default)
    {
        var body = new JsonObject
        {
            ["code"] = _code,
            ["public_key"] = Convert.ToBase64String(_key.ExportSubjectPublicKeyInfo()),
            ["model"] = Model,
            ["android"] = "9",
            ["app_version"] = AppVersion,
        };
        ApiReply? last = null;
        foreach (var host in _hosts) // адреса из QR — по порядку, до первого отвечающего
        {
            Host = host;
            try
            {
                last = await SendRawAsync(HttpMethod.Post, "/api/v1/pair", Bytes(body), sign: false, ct);
                break;
            }
            catch (HttpRequestException) when (host != _hosts[^1])
            {
            }
        }
        if (last is { Ok: true })
        {
            DeviceUuid = Guid.Parse(last.Json.GetProperty("device_uuid").GetString()!);
            Name = last.Json.GetProperty("name").GetString();
        }
        return last!;
    }

    // ------------------------------------------------------------------ подписанные запросы

    public Task<ApiReply> GetAsync(string pathAndQuery, CancellationToken ct = default) => SendRawAsync(HttpMethod.Get, pathAndQuery, [], true, ct);

    public Task<ApiReply> PostAsync(string path, JsonNode? body, CancellationToken ct = default) =>
        SendRawAsync(HttpMethod.Post, path, body == null ? [] : Bytes(body), true, ct);

    public long NextRequestSeq() => Interlocked.Increment(ref _requestSeq);

    /// <summary>Подпись запроса (ADR-0005): METHOD \n PATH?QUERY \n SEQ \n hex(sha256(body)), DER — как у Android Keystore.</summary>
    public string Sign(string method, string pathAndQuery, long seq, byte[] body)
    {
        var canonical = $"{method}\n{pathAndQuery}\n{seq.ToString(CultureInfo.InvariantCulture)}\n{Convert.ToHexStringLower(SHA256.HashData(body))}";
        return Convert.ToBase64String(_key.SignData(Encoding.UTF8.GetBytes(canonical), HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence));
    }

    public HttpRequestMessage BuildRequest(HttpMethod method, string pathAndQuery, byte[]? body = null, long? seq = null, bool sign = true)
    {
        body ??= [];
        var req = new HttpRequestMessage(method, $"https://{Host}{pathAndQuery}");
        if (body.Length > 0 || method == HttpMethod.Post)
        {
            req.Content = new ByteArrayContent(body);
            req.Content.Headers.ContentType = new MediaTypeHeaderValue("application/json");
        }
        if (sign)
        {
            var s = seq ?? NextRequestSeq();
            req.Headers.Add("X-Signa-Device", DeviceUuid.ToString());
            req.Headers.Add("X-Signa-Seq", s.ToString(CultureInfo.InvariantCulture));
            req.Headers.Add("X-Signa-Sig", Sign(method.Method, req.RequestUri!.PathAndQuery, s, body));
        }
        return req;
    }

    public async Task<ApiReply> SendAsync(HttpRequestMessage req, CancellationToken ct = default)
    {
        if (Offline) throw new HttpRequestException("offline (emulated)");
        using var resp = await _http.SendAsync(req, ct);
        var text = await resp.Content.ReadAsStringAsync(ct);
        var json = text.Length == 0 ? default : JsonDocument.Parse(text).RootElement.Clone();
        return new ApiReply((int)resp.StatusCode, json);
    }

    private async Task<ApiReply> SendRawAsync(HttpMethod method, string pathAndQuery, byte[] body, bool sign, CancellationToken ct)
    {
        using var req = BuildRequest(method, pathAndQuery, body, sign: sign);
        return await SendAsync(req, ct);
    }

    private static byte[] Bytes(JsonNode node) => Encoding.UTF8.GetBytes(node.ToJsonString());

    // ------------------------------------------------------------------ синхронизация

    /// <summary>Синхронизация до has_more = false. Возвращает все порции.</summary>
    public async Task<List<JsonElement>> SyncAsync(string scope = "base", int limit = 5000, CancellationToken ct = default)
    {
        var pages = new List<JsonElement>();
        while (true)
        {
            var cursor = scope == "catalog" ? CatalogCursor : BaseCursor;
            var r = await GetAsync($"/api/v1/sync?since={Uri.EscapeDataString(cursor)}&limit={limit}&scope={scope}", ct);
            if (!r.Ok) throw new InvalidOperationException($"sync failed: {r.Status} {r.Json}");
            pages.Add(r.Json);
            var next = r.Json.GetProperty("cursor").GetString()!;
            if (scope == "catalog") CatalogCursor = next; else BaseCursor = next;
            if (!r.Json.GetProperty("has_more").GetBoolean()) return pages;
        }
    }

    // ------------------------------------------------------------------ задания

    public Task<ApiReply> TakeAsync(Guid task, Guid? user = null, CancellationToken ct = default) =>
        PostAsync($"/api/v1/tasks/{task}/take", new JsonObject { ["user"] = user?.ToString() }, ct);

    public Task<ApiReply> ReleaseAsync(Guid task, CancellationToken ct = default) => PostAsync($"/api/v1/tasks/{task}/release", new JsonObject(), ct);

    public Task<ApiReply> FinishAsync(Guid task, Guid finishUuid, IEnumerable<long>? confirmed = null, CancellationToken ct = default, Guid? user = null, string? comment = null) =>
        PostAsync($"/api/v1/tasks/{task}/finish", new JsonObject
        {
            ["uuid"] = finishUuid.ToString(),
            ["user"] = user?.ToString(),
            ["confirmed_discrepancies"] = new JsonArray((confirmed ?? []).Select(x => (JsonNode)x).ToArray()),
            ["comment"] = comment,
        }, ct);

    // ------------------------------------------------------------------ сканы

    /// <summary>Скан в очередь (на ТСД — запись в локальную базу за ≤ 100 мс без сети). Возвращает uuid события.</summary>
    public Guid Scan(Guid? task, string raw, string codeType = "ean13", decimal? qty = null, Guid? user = null, long? item = null) =>
        Enqueue(new JsonObject
        {
            ["kind"] = "scan", ["task"] = task?.ToString(), ["raw"] = raw, ["code_type"] = codeType,
            ["qty"] = qty?.ToString(CultureInfo.InvariantCulture), ["user"] = user?.ToString(), ["item"] = item,
        });

    public Guid Undo(Guid target, Guid? task = null) =>
        Enqueue(new JsonObject { ["kind"] = "undo", ["undo_of"] = target.ToString(), ["task"] = task?.ToString() });

    public Guid SetQty(Guid task, long line, decimal qty, Guid? user = null) =>
        Enqueue(new JsonObject { ["kind"] = "set_qty", ["task"] = task.ToString(), ["line"] = line, ["qty"] = qty.ToString(CultureInfo.InvariantCulture), ["user"] = user?.ToString() });

    public Guid ResetLine(Guid task, long line, Guid? user) =>
        Enqueue(new JsonObject { ["kind"] = "reset_line", ["task"] = task.ToString(), ["line"] = line, ["user"] = user?.ToString() });

    /// <summary>Правка строки по товару — у строки, добавленной на ТСД, id службы ещё нет.</summary>
    public Guid SetQtyByItem(Guid task, long item, decimal qty, Guid? user = null) =>
        Enqueue(new JsonObject { ["kind"] = "set_qty", ["task"] = task.ToString(), ["item"] = item, ["qty"] = qty.ToString(CultureInfo.InvariantCulture), ["user"] = user?.ToString() });

    public Guid ResetItem(Guid task, long item, Guid? user) =>
        Enqueue(new JsonObject { ["kind"] = "reset_line", ["task"] = task.ToString(), ["item"] = item, ["user"] = user?.ToString() });

    public Task<ApiReply> DiscrepanciesAsync(Guid task, Guid? user = null, CancellationToken ct = default) =>
        GetAsync($"/api/v1/tasks/{task}/discrepancies" + (user is { } u ? $"?user={u}" : ""), ct);

    private Guid Enqueue(JsonObject e)
    {
        var uuid = Guid.NewGuid();
        e["uuid"] = uuid.ToString();
        e["t"] = Now();
        lock (_queueLock)
        {
            e["seq"] = Interlocked.Increment(ref _eventSeq);
            _queue.Add(e);
        }
        return uuid;
    }

    /// <summary>
    /// Отправить очередь пачками до <paramref name="batchSize"/>. После ответа удаляются события до accepted_to_seq.
    /// <paramref name="resend"/> — каждую пачку отправить ещё раз (ответ «потерялся»): служба должна ответить так же.
    /// </summary>
    public async Task<List<ApiReply>> FlushAsync(int batchSize = 500, bool resend = false, CancellationToken ct = default)
    {
        var replies = new List<ApiReply>();
        while (true)
        {
            JsonObject[] batch;
            lock (_queueLock) batch = _queue.Take(batchSize).ToArray();
            if (batch.Length == 0) return replies;
            var body = Bytes(new JsonObject { ["events"] = new JsonArray(batch.Select(x => x.DeepClone()).ToArray()) });
            var r = await SendRawAsync(HttpMethod.Post, "/api/v1/scans", body, true, ct);
            if (resend) r = await SendRawAsync(HttpMethod.Post, "/api/v1/scans", body, true, ct);
            replies.Add(r);
            if (!r.Ok) return replies;
            var accepted = r.Json.GetProperty("accepted_to_seq").GetInt64();
            lock (_queueLock) _queue.RemoveAll(x => x["seq"]!.GetValue<long>() <= accepted);
        }
    }

    public Task<ApiReply> HeartbeatAsync(string? lastError = null, CancellationToken ct = default) =>
        PostAsync("/api/v1/device/heartbeat", new JsonObject
        {
            ["app_version"] = AppVersion, ["model"] = Model, ["android"] = "9", ["battery"] = 87, ["unsent"] = Unsent,
            ["t"] = Now(), ["tz"] = ClockOffset == TimeSpan.FromHours(3) ? "Europe/Moscow" : "Asia/Tashkent", ["last_error"] = lastError,
        }, ct);
}
