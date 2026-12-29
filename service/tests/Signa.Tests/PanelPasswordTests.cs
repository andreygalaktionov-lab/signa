using System.Net;
using Signa.Service.Panel;
using Signa.Service.Security;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Пароль на панель (ADR-0011): хранение, срок входа, перебор — без службы.</summary>
public sealed class PanelPasswordTests : IDisposable
{
    private sealed class Clock : TimeProvider
    {
        public DateTimeOffset Now = new(2026, 12, 29, 9, 0, 0, TimeSpan.Zero);
        public override DateTimeOffset GetUtcNow() => Now;
    }

    private static readonly IPAddress Pc = IPAddress.Parse("192.168.1.20");
    private readonly string _dir = TestPaths.NewTempDir("pwd");
    private readonly Clock _clock = new();
    private readonly PanelPassword _p;

    public PanelPasswordTests() => _p = new PanelPassword(_dir, _clock);
    public void Dispose() => TestPaths.TryDelete(_dir);

    [Fact]
    public void Password_is_hashed_and_first_one_wins()
    {
        Assert.False(_p.IsSet);
        Assert.False(_p.Verify("", null));
        Assert.Null(_p.NewToken());
        Assert.True(_p.TrySetFirst("склад-2026"));
        Assert.False(_p.TrySetFirst("другой-пароль"));
        Assert.DoesNotContain("склад", File.ReadAllText(_p.FilePath));
        Assert.True(_p.Verify("склад-2026", Pc));
        Assert.False(_p.Verify("другой-пароль", Pc));
    }

    [Fact]
    public void Session_expires_and_cannot_be_forged_or_extended()
    {
        _p.Set("password1");
        var t = _p.NewToken()!;
        Assert.True(_p.IsValidToken(t));
        var dot = t.IndexOf('.');
        Assert.False(_p.IsValidToken(long.Parse(t[..dot]) + 1000 + t[dot..]));
        Assert.False(_p.IsValidToken(t[..^1] + (t[^1] == '0' ? '1' : '0')));
        foreach (var bad in new[] { null, "", ".", "1", "abc.def", t[..dot], t[..(dot + 1)] }) Assert.False(_p.IsValidToken(bad));
        _clock.Now += PanelPassword.SessionLife;
        Assert.False(_p.IsValidToken(t));
    }

    [Fact]
    public void Changing_or_deleting_the_password_closes_sessions()
    {
        _p.Set("password1");
        var t = _p.NewToken();
        _p.Set("password1"); // тот же пароль — другая соль
        Assert.False(_p.IsValidToken(t));
        t = _p.NewToken();
        File.Delete(_p.FilePath);
        Assert.False(_p.IsValidToken(t));
        Assert.False(_p.IsSet);
    }

    [Fact]
    public void Empty_password_file_does_not_open_the_panel()
    {
        File.WriteAllText(_p.FilePath, "");
        Assert.True(_p.IsSet); // «Придумайте пароль» не предлагается
        Assert.False(_p.Verify("", null));
        Assert.False(_p.TrySetFirst("password1"));
        Assert.Null(_p.NewToken());
    }

    [Fact]
    public void Guessing_is_slowed_down_per_address()
    {
        _p.Set("password1");
        for (var i = 0; i < 5; i++) Assert.False(_p.Verify("wrong-" + i, Pc));
        Assert.True(_p.IsLocked(Pc));
        Assert.False(_p.Verify("password1", Pc));
        Assert.True(_p.Verify("password1", IPAddress.Parse("192.168.1.21"))); // другой компьютер не страдает
        _clock.Now += TimeSpan.FromMinutes(1);
        Assert.True(_p.Verify("password1", Pc));
    }

    [Theory]
    [InlineData("/tasks?page=2", "/tasks?page=2")]
    [InlineData("//evil.example", "/")]
    [InlineData("/\\evil.example", "/")]
    [InlineData("https://evil.example", "/")]
    [InlineData("/login?next=/", "/")]
    [InlineData("/a\r\nSet-Cookie: x", "/")]
    [InlineData(null, "/")]
    public void After_login_only_panel_pages_open(string? next, string expected) => Assert.Equal(expected, AuthPages.LocalPath(next));
}

/// <summary>Пароль на панель и резервные копии на живой службе.</summary>
[Collection(ServiceCollection.Name)]
public sealed class PanelAccessTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private static HttpClient Stranger() => new(new HttpClientHandler { AllowAutoRedirect = false, UseCookies = false });

    private static FormUrlEncodedContent Form(params (string, string)[] f) => new(f.Select(x => KeyValuePair.Create(x.Item1, x.Item2)));

    [Fact]
    public async Task Every_page_needs_the_password_except_the_open_ones()
    {
        using var http = Stranger();
        foreach (var path in PanelEndpoints.Sections.Select(s => "/" + s.Slug).Append("/backups/file?name=x").Append("/exchange/barcodes").Append("/settings/"))
        {
            var r = await http.GetAsync(f.PanelUrl(path));
            Assert.Equal(HttpStatusCode.Redirect, r.StatusCode);
            Assert.StartsWith("/login?next=%2F", r.Headers.Location!.OriginalString);
        }
        foreach (var path in new[] { "/users/save", "/devices/pair", "/backups/create", "/backups/restore", "/backups/upload", "/settings/password", "/exchange/upload" })
            Assert.StartsWith("/login", (await http.PostAsync(f.PanelUrl(path), Form(("name", "x")))).Headers.Location!.OriginalString);

        foreach (var path in new[] { "/health", "/login", "/panel.css", "/fonts/manrope-latin.woff2" })
            Assert.Equal(HttpStatusCode.OK, (await http.GetAsync(f.PanelUrl(path))).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await http.GetAsync(f.PanelUrl(AppDownload.UrlPath))).StatusCode); // ТСД качает без пароля; APK в тестах нет
        // Пароль уже есть: придумать новый без старого нельзя.
        Assert.Equal("/login", (await http.PostAsync(f.PanelUrl("/password"), Form(("password", "hacker-1")))).Headers.Location!.OriginalString);
    }

    [Fact]
    public async Task Login_returns_to_the_page_and_logout_forgets()
    {
        using var http = Stranger();
        var bad = await http.PostAsync(f.PanelUrl("/login"), Form(("password", "wrong-one"), ("next", "/tasks")));
        Assert.Equal(HttpStatusCode.OK, bad.StatusCode);
        Assert.Contains("Пароль не подошёл", await bad.Content.ReadAsStringAsync());
        Assert.False(bad.Headers.Contains("Set-Cookie"));

        var ok = await http.PostAsync(f.PanelUrl("/login"), Form(("password", PanelLogin.Password), ("next", "/tasks")));
        Assert.Equal("/tasks", ok.Headers.Location!.OriginalString);
        var cookie = ok.Headers.GetValues("Set-Cookie").Single();
        Assert.Contains("httponly", cookie, StringComparison.OrdinalIgnoreCase);
        http.DefaultRequestHeaders.Add("Cookie", cookie.Split(';')[0]);
        Assert.Equal(HttpStatusCode.OK, (await http.GetAsync(f.PanelUrl("/tasks"))).StatusCode);
        Assert.Contains("signa_panel=;", (await http.PostAsync(f.PanelUrl("/logout"), null)).Headers.GetValues("Set-Cookie").Single());

        // Чужой сайт не может отправить форму входа.
        var req = new HttpRequestMessage(HttpMethod.Post, f.PanelUrl("/login")) { Content = Form(("password", PanelLogin.Password)) };
        req.Headers.Add("Origin", "http://evil.example");
        Assert.Equal(HttpStatusCode.Forbidden, (await http.SendAsync(req)).StatusCode);
    }

    [Fact]
    public async Task Tsd_api_does_not_ask_for_the_panel_password()
    {
        using var emu = await f.PairedAsync();
        Assert.True((await emu.HeartbeatAsync()).Ok);
    }
}
