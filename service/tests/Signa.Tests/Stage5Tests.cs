using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using Signa.Service.Api;
using Signa.Service.Panel;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>
/// Этап 5a (установщик): панель, открытая через localhost (ярлык в меню «Пуск»), всё равно даёт рабочие QR —
/// с сетевыми адресами компьютера; раздача APK приложения ТСД с порта панели.
/// </summary>
[Collection(ServiceCollection.Name)]
public sealed class Stage5Tests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private static bool HasLanAddress() => NetworkInterface.GetAllNetworkInterfaces()
        .Where(n => n.OperationalStatus == OperationalStatus.Up && n.NetworkInterfaceType != NetworkInterfaceType.Loopback)
        .SelectMany(n => n.GetIPProperties().UnicastAddresses)
        .Any(a => a.Address.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a.Address)
                  && !a.Address.ToString().StartsWith("169.254.", StringComparison.Ordinal));

    [Theory]
    [InlineData("localhost")]
    [InlineData("LOCALHOST")]
    [InlineData("127.0.0.1")]
    [InlineData("[::1]")]
    [InlineData(null)]
    public void Qr_hosts_from_localhost_are_lan_addresses(string? panelHost)
    {
        var hosts = Pairing.ServiceHosts(panelHost, 7443);
        Assert.All(hosts, h =>
        {
            Assert.EndsWith(":7443", h);
            Assert.DoesNotContain("localhost", h, StringComparison.OrdinalIgnoreCase);
            Assert.False(h.StartsWith("127.", StringComparison.Ordinal) || h.StartsWith("[::1]", StringComparison.Ordinal), h);
        });
        Assert.Equal(Pairing.ServiceHosts(null, 7443), hosts);
        Assert.InRange(hosts.Count, HasLanAddress() ? 1 : 0, 4);
    }

    [Fact]
    public void Qr_hosts_put_the_panel_address_first()
    {
        var hosts = Pairing.ServiceHosts("192.168.77.5", 7443);
        Assert.Equal("192.168.77.5:7443", hosts[0]);
        Assert.Equal(hosts.Distinct().Count(), hosts.Count);
        Assert.Equal(Pairing.LanHosts("192.168.77.5").Select(h => h + ":7443"), hosts);
        Assert.StartsWith("http://192.168.77.5:7080/app/signa-tsd.apk", AppDownload.Url("192.168.77.5", 7080));
    }

    [Fact]
    public async Task Apk_is_served_from_the_panel_with_version_and_lan_qr()
    {
        var dir = TestPaths.NewTempDir("apk");
        var old = AppDownload.Directory;
        AppDownload.Directory = dir;
        try
        {
            // Нет APK — понятная подсказка и 404.
            var empty = await f.Panel.GetStringAsync(f.PanelUrl("/devices"));
            Assert.Contains("Приложение для ТСД", empty);
            Assert.Contains("Запустите установщик Signa ещё раз", empty);
            Assert.Equal(HttpStatusCode.NotFound, (await f.Panel.GetAsync(f.PanelUrl(AppDownload.UrlPath))).StatusCode);

            var apk = new byte[300_000];
            Random.Shared.NextBytes(apk);
            await File.WriteAllBytesAsync(Path.Combine(dir, AppDownload.FileName), apk);
            await File.WriteAllTextAsync(Path.Combine(dir, "version.json"),
                """{"versionName":"0.2.0","versionCode":2,"sha256":"ab12cd","size":300000}""");

            var page = await f.Panel.GetStringAsync(f.PanelUrl("/devices?lang=en"));
            Assert.Contains("TSD app", page);
            Assert.Contains("Version 0.2.0, 0.3 MB", page);
            Assert.Contains("ab12cd", page);
            Assert.Contains("<svg", page);
            // Панель открыта через 127.0.0.1, а в QR — сетевой адрес компьютера.
            if (HasLanAddress())
            {
                Assert.DoesNotContain($"http://127.0.0.1:{f.PanelPort}/app/", page);
                Assert.Contains($":{f.PanelPort}/app/signa-tsd.apk</code>", page);
            }
            Assert.Contains("Ilovani yuklab olish", await f.Panel.GetStringAsync(f.PanelUrl("/devices?lang=uz")));

            var r = await f.Panel.GetAsync(f.PanelUrl(AppDownload.UrlPath));
            Assert.Equal(HttpStatusCode.OK, r.StatusCode);
            Assert.Equal("application/vnd.android.package-archive", r.Content.Headers.ContentType!.MediaType);
            Assert.Equal(apk, await r.Content.ReadAsByteArrayAsync());

            // APK не раздаётся с порта API ТСД (там только API).
            using var handler = new HttpClientHandler { ServerCertificateCustomValidationCallback = (_, _, _, _) => true };
            using var api = new HttpClient(handler);
            Assert.Equal(HttpStatusCode.NotFound, (await api.GetAsync($"https://127.0.0.1:{f.ApiPort}{AppDownload.UrlPath}")).StatusCode);

            // Без version.json — файл всё равно раздаётся, версия «?».
            File.Delete(Path.Combine(dir, "version.json"));
            Assert.Contains("Версия ?, 0,3 МБ", await f.Panel.GetStringAsync(f.PanelUrl("/devices?lang=ru")));
        }
        finally
        {
            AppDownload.Directory = old;
            TestPaths.TryDelete(dir);
        }
    }
}
