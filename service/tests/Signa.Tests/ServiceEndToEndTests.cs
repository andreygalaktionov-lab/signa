using Signa.Service.Panel;
using System.Net;
using System.Security.Cryptography;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Npgsql;
using Signa.Data.Migrations;
using Signa.Service;
using Signa.Service.Security;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>
/// Служба целиком, как в консольном режиме: свой PostgreSQL (initdb + миграции), /health на обоих портах,
/// HTTPS с закреплённым отпечатком (ADR-0005), панель на трёх языках, корректная остановка и повторный запуск.
/// </summary>
[Collection(ServiceCollection.Name)]
public sealed class ServiceEndToEndTests : IDisposable
{
    private readonly string _root = TestPaths.NewTempDir("svc");
    private readonly int _panelPort = TestPaths.FreePort();
    private readonly int _apiPort = TestPaths.FreePort();
    private readonly int _pgPort = TestPaths.FreePort();

    public void Dispose()
    {
        NpgsqlConnection.ClearAllPools();
        TestPaths.TryDelete(_root);
    }

    private WebApplication BuildApp() => SignaApp.Build(
    [
        $"--Signa:DataRoot={_root}",
        $"--Signa:PanelPort={_panelPort}",
        $"--Signa:ApiPort={_apiPort}",
        $"--Signa:Postgres:Port={_pgPort}",
        $"--Signa:Postgres:BinDir={PgBinaries.Locate()}",
        "--Signa:DefaultLanguage=uz",
    ]);

    private static async Task<JsonElement> WaitHealthyAsync(HttpClient http, string url)
    {
        var deadline = DateTime.UtcNow.AddSeconds(90);
        while (true)
        {
            var resp = await http.GetAsync(url);
            var json = JsonDocument.Parse(await resp.Content.ReadAsStringAsync()).RootElement;
            var status = json.GetProperty("status").GetString();
            if (status == "ok")
            {
                Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
                return json;
            }
            Assert.Equal(HttpStatusCode.ServiceUnavailable, resp.StatusCode);
            Assert.True(status == "starting", $"health: {json}");
            Assert.True(DateTime.UtcNow < deadline, "service did not become healthy in 90 s");
            await Task.Delay(250);
        }
    }

    [Fact]
    public async Task Database_failure_is_reported_in_health_and_panel_with_what_to_do()
    {
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(10) };
        var app = SignaApp.Build(
        [
            $"--Signa:DataRoot={_root}", $"--Signa:PanelPort={_panelPort}", $"--Signa:ApiPort={_apiPort}",
            $"--Signa:Postgres:BinDir={Path.Combine(_root, "no-pgsql")}", "--Signa:DefaultLanguage=ru",
        ]);
        await app.StartAsync();
        try
        {
            JsonElement json;
            var deadline = DateTime.UtcNow.AddSeconds(30);
            do
            {
                var resp = await http.GetAsync($"http://127.0.0.1:{_panelPort}/health");
                Assert.Equal(HttpStatusCode.ServiceUnavailable, resp.StatusCode);
                json = JsonDocument.Parse(await resp.Content.ReadAsStringAsync()).RootElement;
                if (json.GetProperty("status").GetString() == "fail") break;
                await Task.Delay(100);
            } while (DateTime.UtcNow < deadline);

            Assert.Equal("fail", json.GetProperty("status").GetString());
            Assert.Equal("failed", json.GetProperty("db").GetProperty("state").GetString());
            Assert.Contains("BinDir", json.GetProperty("db").GetProperty("error").GetString());

            await PanelLogin.SetPasswordAsync(http, $"http://127.0.0.1:{_panelPort}"); // вход работает и без базы
            var home = await http.GetStringAsync($"http://127.0.0.1:{_panelPort}/");
            Assert.Contains("перезапустите службу Signa", home);
            Assert.Contains("BinDir", home);
        }
        finally
        {
            await app.StopAsync();
            await app.DisposeAsync();
        }
    }

    [Fact]
    public async Task Service_starts_migrates_serves_health_and_panel_then_restarts_cleanly()
    {
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(10) };
        string fingerprint;

        var app = BuildApp();
        await app.StartAsync();
        try
        {
            var health = await WaitHealthyAsync(http, $"http://127.0.0.1:{_panelPort}/health");
            Assert.Equal(new EmbeddedMigrationSource().Load()[^1].Version, health.GetProperty("db").GetProperty("schema_version").GetInt32());
            Assert.True(health.GetProperty("db").GetProperty("reachable").GetBoolean());
            Assert.Equal(0, health.GetProperty("queues").GetProperty("outbox_pending").GetInt64());
            fingerprint = health.GetProperty("tls").GetProperty("cert_sha256").GetString()!;
            Assert.Equal(CertificateStore.LoadOrCreate(Path.Combine(_root, "secrets")).Sha256, fingerprint);

            // API ТСД: HTTPS, сертификат принимается только по отпечатку — как сделает приложение ТСД.
            string? seen = null;
            using var pinned = new HttpClient(new HttpClientHandler
            {
                ServerCertificateCustomValidationCallback = (_, cert, _, _) =>
                {
                    seen = Convert.ToHexStringLower(SHA256.HashData(cert!.RawData));
                    return seen == fingerprint;
                },
            });
            var apiHealth = await pinned.GetAsync($"https://127.0.0.1:{_apiPort}/health");
            Assert.Equal(HttpStatusCode.OK, apiHealth.StatusCode);
            Assert.Equal(fingerprint, seen);

            // Панель — только на своём порту; на порту API её нет.
            Assert.Equal(HttpStatusCode.NotFound, (await pinned.GetAsync($"https://127.0.0.1:{_apiPort}/")).StatusCode);

            await PanelLogin.SetPasswordAsync(http, $"http://127.0.0.1:{_panelPort}");
            // Язык по умолчанию из настроек (uz), переключатель запоминается в cookie.
            var home = await http.GetStringAsync($"http://127.0.0.1:{_panelPort}/");
            Assert.Contains("<html lang=\"uz\">", home);
            Assert.Contains("Bosh sahifa", home);
            Assert.Contains(CertificateStore.Pretty(fingerprint), home);

            foreach (var (lang, title) in new[] { ("ru", "Устройства"), ("uz", "Qurilmalar"), ("en", "Devices") })
            {
                var resp = await http.GetAsync($"http://127.0.0.1:{_panelPort}/devices?lang={lang}");
                Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
                var page = await resp.Content.ReadAsStringAsync();
                Assert.Contains($"<html lang=\"{lang}\">", page);
                Assert.Contains($"<h1>{title}</h1>", page);
                Assert.Contains($"signa_lang={lang}", string.Join(";", resp.Headers.GetValues("Set-Cookie")));
            }

            foreach (var (slug, _) in PanelEndpoints.Sections)
                Assert.Equal(HttpStatusCode.OK, (await http.GetAsync($"http://127.0.0.1:{_panelPort}/{slug}")).StatusCode);

            Assert.Equal("text/css", (await http.GetAsync($"http://127.0.0.1:{_panelPort}/panel.css")).Content.Headers.ContentType?.MediaType);
            Assert.NotEmpty(Directory.GetFiles(Path.Combine(_root, "logs"), "signa-*.log"));
        }
        finally
        {
            NpgsqlConnection.ClearAllPools();
            await app.StopAsync();
            await app.DisposeAsync();
        }

        // Остановка службы останавливает PostgreSQL.
        Assert.False(File.Exists(Path.Combine(_root, "pgdata", "postmaster.pid")));

        // Повторный запуск: кластер и сертификат те же, миграции не накатываются заново.
        var app2 = BuildApp();
        await app2.StartAsync();
        try
        {
            var health = await WaitHealthyAsync(http, $"http://127.0.0.1:{_panelPort}/health");
            Assert.Equal(fingerprint, health.GetProperty("tls").GetProperty("cert_sha256").GetString());
            Assert.Equal(new EmbeddedMigrationSource().Load()[^1].Version, health.GetProperty("db").GetProperty("schema_version").GetInt32());
            // Суточная копия к этому времени может уже быть; копии «перед обновлением» быть не должно.
            Assert.Empty(Directory.Exists(Path.Combine(_root, "backups")) ? Directory.GetFiles(Path.Combine(_root, "backups"), "pre-migrate-*") : []);
        }
        finally
        {
            NpgsqlConnection.ClearAllPools();
            await app2.StopAsync();
            await app2.DisposeAsync();
        }
    }
}
