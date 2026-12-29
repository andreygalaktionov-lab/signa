using System.Text.Json;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.Extensions.DependencyInjection;
using Npgsql;
using Signa.Emulator;
using Signa.Service;
using Signa.Service.Api;
using Signa.Service.Hosting;
using Signa.Service.Security;

namespace Signa.Tests.Infrastructure;

/// <summary>
/// Служба целиком (initdb, миграции, Kestrel с HTTPS на самоподписанном сертификате) — одна на класс тестов API ТСД.
/// Тесты одного класса делят базу, поэтому каждый заводит свои товары и задания (<see cref="SeedAsync"/>).
/// </summary>
public sealed class ApiFixture : IAsyncLifetime
{
    private readonly string _root = TestPaths.NewTempDir("api");
    private static int _ean = Random.Shared.Next(100_000, 900_000) * 1000;

    public int PanelPort { get; } = TestPaths.FreePort();
    public int ApiPort { get; } = TestPaths.FreePort();
    public WebApplication App { get; private set; } = null!;
    public NpgsqlDataSource Ds { get; private set; } = null!;
    public string CertSha256 { get; private set; } = "";
    public HttpClient Panel { get; } = new(new HttpClientHandler { AllowAutoRedirect = false, UseCookies = false }) { Timeout = TimeSpan.FromSeconds(60) };

    public async Task InitializeAsync()
    {
        App = SignaApp.Build(
        [
            $"--Signa:DataRoot={_root}", $"--Signa:PanelPort={PanelPort}", $"--Signa:ApiPort={ApiPort}",
            $"--Signa:Postgres:Port={TestPaths.FreePort()}", $"--Signa:Postgres:BinDir={PgBinaries.Locate()}", "--Signa:DefaultLanguage=ru",
            "--Serilog:MinimumLevel:Default=Warning",
        ]);
        await App.StartAsync();
        var db = App.Services.GetRequiredService<Database>();
        var deadline = DateTime.UtcNow.AddSeconds(120);
        while (db.Stage != DatabaseStage.Ready)
        {
            if (db.Stage == DatabaseStage.Failed || DateTime.UtcNow > deadline) throw new InvalidOperationException("service did not start: " + db.Error);
            await Task.Delay(200);
        }
        Ds = db.DataSource!;
        await PanelLogin.SetPasswordAsync(Panel, PanelUrl(""));
        CertSha256 = App.Services.GetRequiredService<CertificateStore>().Sha256;
    }

    public async Task DisposeAsync()
    {
        Panel.Dispose();
        await App.StopAsync();
        await App.DisposeAsync();
        NpgsqlConnection.ClearAllPools();
        TestPaths.TryDelete(_root);
    }

    public string PanelUrl(string path) => $"http://127.0.0.1:{PanelPort}{path}";

    public async Task<string> NewQrAsync()
    {
        var code = await Pairing.CreateCodeAsync(Ds, [$"127.0.0.1:{ApiPort}"], CertSha256, default);
        return code.QrText;
    }

    /// <summary>Новый ТСД, подключённый по свежему коду.</summary>
    public async Task<TsdEmulator> PairedAsync(TimeSpan? clockOffset = null)
    {
        var emu = new TsdEmulator(await NewQrAsync()) { ClockOffset = clockOffset ?? TimeSpan.FromHours(5) };
        var r = await emu.PairAsync();
        if (!r.Ok) throw new InvalidOperationException($"pair failed: {r.Status} {r.Json}");
        return emu;
    }

    public static string NextEan() => ExcelImportTests.Ean(Interlocked.Increment(ref _ean));

    /// <summary>
    /// Товар A (ШК штуки и ШК короба × 12), товар B с маркировкой (ШК = GTIN), задание инвентаризации с двумя строками
    /// (план 10 и 5, в базовых единицах).
    /// </summary>
    public async Task<Seeded> SeedAsync(bool multiExecutor = true, string kind = "inventory")
    {
        var s = new Seeded { EanA = NextEan(), EanBoxA = NextEan(), EanB = NextEan(), EanC = NextEan() };
        await using var c = await Ds.OpenConnectionAsync();
        var tag = Guid.NewGuid().ToString("N")[..8];
        s.ItemA = await c.ExecuteScalarAsync<long>("insert into item (code, name, search_text) values (@code, @name, lower(replace(@code || '|' || @name, ' ', ''))) returning id",
            new { code = "A-" + tag, name = "Сок Bahor " + tag });
        s.ItemB = await c.ExecuteScalarAsync<long>("insert into item (code, name, uses_marking, search_text) values (@code, 'Сигареты', true, lower(@code)) returning id",
            new { code = "B-" + tag });
        s.ItemC = await c.ExecuteScalarAsync<long>("insert into item (code, name, search_text) values (@code, 'Чай', lower(@code)) returning id",
            new { code = "C-" + tag });
        s.BoxA = await c.ExecuteScalarAsync<long>("insert into package (item_id, name, factor) values (@i, 'короб', 12) returning id", new { i = s.ItemA });
        await c.ExecuteAsync("""
            insert into barcode (value, item_id, package_id, source) values (@a, @ia, null, 'excel'), (@box, @ia, @pbox, 'excel'),
                                                                            (@b, @ib, null, 'excel'), (@cc, @ic, null, 'excel')
            """, new { a = s.EanA, ia = s.ItemA, box = s.EanBoxA, pbox = s.BoxA, b = s.EanB, ib = s.ItemB, cc = s.EanC, ic = s.ItemC });
        s.TaskId = await c.ExecuteScalarAsync<long>(
            "insert into task (kind, source, number, multi_executor) values (@kind, 'excel', @n, @m) returning id",
            new { kind, n = "ИНВ-" + tag, m = multiExecutor });
        s.Task = await c.ExecuteScalarAsync<Guid>("select uuid from task where id = @id", new { id = s.TaskId });
        s.LineA = await c.ExecuteScalarAsync<long>("insert into task_line (task_id, line_no, item_id, plan) values (@t, 1, @i, 10) returning id", new { t = s.TaskId, i = s.ItemA });
        s.LineB = await c.ExecuteScalarAsync<long>("insert into task_line (task_id, line_no, item_id, plan) values (@t, 2, @i, 5) returning id", new { t = s.TaskId, i = s.ItemB });
        return s;
    }

    /// <summary>Код маркировки товара B: (01) GTIN-14 (21) серийный номер GS (93) код проверки.</summary>
    public static string Marking(Seeded s, string serial) => $"010{s.EanB}21{serial}\u001D93AbCd";

    public async Task<Guid> UserAsync(string role)
    {
        await using var c = await Ds.OpenConnectionAsync();
        return await c.ExecuteScalarAsync<Guid>("insert into app_user (name, role) values (@n, @role) returning uuid", new { n = "Кладовщик " + role, role });
    }

    public async Task<T> ScalarAsync<T>(string sql, object? args = null)
    {
        await using var c = await Ds.OpenConnectionAsync();
        return (await c.ExecuteScalarAsync<T>(sql, args))!;
    }

    public async Task<decimal> FactAsync(long line) => await ScalarAsync<decimal>("select fact from task_line where id = @line", new { line });
}

/// <summary>Панель закрыта паролем (ADR-0011): тесты задают его, как владелец при первом открытии, и дальше ходят с cookie входа.</summary>
public static class PanelLogin
{
    public const string Password = "test-panel-1";

    public static async Task SetPasswordAsync(HttpClient http, string baseUrl)
    {
        var r = await http.PostAsync(baseUrl + "/password", new FormUrlEncodedContent(new Dictionary<string, string> { ["password"] = Password }));
        if (r.Headers.TryGetValues("Set-Cookie", out var set)) http.DefaultRequestHeaders.Add("Cookie", set.Single().Split(';')[0]);
        else if (r.RequestMessage!.RequestUri!.AbsolutePath == "/password") throw new InvalidOperationException("panel password was not set: " + r.StatusCode);
    }
}

public sealed class Seeded
{
    public string EanA = "", EanBoxA = "", EanB = "", EanC = "";
    public long ItemA, ItemB, ItemC, BoxA, TaskId, LineA, LineB;
    public Guid Task;
}

public static class Json
{
    public static decimal Dec(this JsonElement e, string name) =>
        decimal.Parse(e.GetProperty(name).GetString()!, System.Globalization.CultureInfo.InvariantCulture);

    public static decimal FactOf(this JsonElement reply, long line) =>
        reply.GetProperty("facts").EnumerateArray().Single(f => f.GetProperty("line").GetInt64() == line).Dec("fact");

    public static List<string> RejectedCodes(this JsonElement reply) =>
        reply.GetProperty("rejected").EnumerateArray().Select(r => r.GetProperty("code").GetString()!).ToList();
}
