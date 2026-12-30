using System.Collections;
using System.Globalization;
using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using Signa.Service.Panel;
using Signa.Service.Security;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

public sealed class LocalizationTests
{
    private static Dictionary<string, string> Strings(string lang)
    {
        var set = PanelText.Resources.GetResourceSet(CultureInfo.GetCultureInfo(lang), createIfNotExists: true, tryParents: false)
                  ?? throw new InvalidOperationException($"No resources for {lang}");
        return set.Cast<DictionaryEntry>().ToDictionary(e => (string)e.Key, e => (string)e.Value!);
    }

    [Fact]
    public void All_three_languages_have_the_same_keys()
    {
        // ru — нейтральные ресурсы сборки.
        var ru = PanelText.Resources.GetResourceSet(CultureInfo.InvariantCulture, true, false)!
            .Cast<DictionaryEntry>().Select(e => (string)e.Key).ToHashSet();
        Assert.NotEmpty(ru);
        foreach (var lang in new[] { "uz", "en" })
            Assert.Equal(ru.Order(), Strings(lang).Keys.Order());
    }

    [Fact]
    public void Every_panel_section_has_title_and_description()
    {
        foreach (var lang in PanelText.Languages)
        foreach (var (_, key) in PanelEndpoints.Sections)
        {
            Assert.NotEqual("nav." + key, PanelText.Get("nav." + key, lang));
            Assert.NotEqual("desc." + key, PanelText.Get("desc." + key, lang));
        }
    }

    [Fact]
    public void Uzbek_uses_modifier_letters_not_ascii_apostrophes()
    {
        // oʻ/gʻ — U+02BB (ADR-0003). ASCII ' и типографские ‘ ’ ломают НСтр и выглядят неправильно.
        foreach (var (key, value) in Strings("uz"))
            Assert.True(value.IndexOfAny(['\'', '‘', '’', '`']) < 0, $"{key}: '{value}'");
        Assert.Contains("Oʻzbekcha", PanelText.Get("lang.uz", "uz"));
    }

    [Fact]
    public void Texts_resolve_per_language_with_fallback_to_russian()
    {
        Assert.Equal("Главная", PanelText.Get("nav.home", "ru"));
        Assert.Equal("Bosh sahifa", PanelText.Get("nav.home", "uz"));
        Assert.Equal("Home", PanelText.Get("nav.home", "en"));
        Assert.Equal("Главная", PanelText.Get("nav.home", "de"));
        Assert.Equal("no.such.key", PanelText.Get("no.such.key", "en"));
    }
}

public sealed class NetworkFilterTests
{
    [Theory]
    [InlineData("127.0.0.1", true)]
    [InlineData("::1", true)]
    [InlineData("10.1.2.3", true)]
    [InlineData("172.16.0.5", true)]
    [InlineData("172.31.255.1", true)]
    [InlineData("192.168.1.20", true)]
    [InlineData("169.254.10.10", true)]
    [InlineData("100.100.1.1", true)]
    [InlineData("fe80::1", true)]
    [InlineData("fd12:3456::1", true)]
    [InlineData("::ffff:192.168.1.20", true)]
    [InlineData("172.32.0.1", false)]
    [InlineData("8.8.8.8", false)]
    [InlineData("213.230.64.1", false)]
    [InlineData("2001:4860::8888", false)]
    [InlineData("::ffff:8.8.8.8", false)]
    public void Panel_is_reachable_from_local_network_only(string ip, bool allowed) =>
        Assert.Equal(allowed, NetworkFilter.IsLocalNetwork(IPAddress.Parse(ip)));

    [Theory]
    [InlineData("/api/v1/scans", "213.230.64.1", true)]
    [InlineData("/api/1c/v1/results", "213.230.64.1", false)]
    [InlineData("/health", "213.230.64.1", false)]
    [InlineData("/api/v10", "213.230.64.1", false)]
    [InlineData("/api/1c/v1/results", "192.168.1.20", true)]
    public void From_the_internet_only_devices_reach_the_api(string path, string ip, bool allowed) =>
        Assert.Equal(allowed, NetworkFilter.ApiAllowed(path, IPAddress.Parse(ip)));

    [Theory]
    [InlineData("84.54.70.10", "84.54.70.10:7443", null)]
    [InlineData(" https://Sklad.Example.uz:17443/ ", "sklad.example.uz:17443", null)]
    [InlineData("", "", null)]
    [InlineData("192.168.1.5", null, "ext.local")]
    [InlineData("100.70.1.5:7443", null, "ext.local")]
    [InlineData("10.1", null, "ext.bad")]
    [InlineData("84.54.70.300", null, "ext.bad")]
    [InlineData("84.54.70.10:0", null, "ext.bad")]
    [InlineData("a.uz,b.uz", null, "ext.bad")]
    [InlineData("a.uz&fp=1", null, "ext.bad")]
    [InlineData("localhost", null, "ext.bad")]
    public void External_address_is_checked(string text, string? value, string? error) =>
        Assert.Equal((value, error), Signa.Service.Api.ExternalAddress.Parse(text, 7443));
}

public sealed class CertificateStoreTests : IDisposable
{
    private readonly string _dir = TestPaths.NewTempDir("cert");

    public void Dispose() => TestPaths.TryDelete(_dir);

    [Fact]
    public void Certificate_is_created_once_and_fingerprint_is_stable()
    {
        var a = CertificateStore.LoadOrCreate(_dir);
        var b = CertificateStore.LoadOrCreate(_dir);

        Assert.Equal(a.Sha256, b.Sha256);
        Assert.Equal(Convert.ToHexStringLower(SHA256.HashData(a.Certificate.RawData)), a.Sha256);
        Assert.Matches("^[0-9a-f]{64}$", a.Sha256);
        Assert.True(a.Certificate.HasPrivateKey);
        Assert.NotNull(a.Certificate.GetECDsaPublicKey());
        Assert.True(a.Certificate.NotAfter > DateTime.UtcNow.AddYears(19));
        Assert.Single(Directory.GetFiles(_dir));
    }

    [Fact]
    public void Pretty_fingerprint_groups_bytes()
    {
        Assert.Equal("AB:CD:01", CertificateStore.Pretty("abcd01"));
    }
}
