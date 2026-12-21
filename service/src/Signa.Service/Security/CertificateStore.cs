using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace Signa.Service.Security;

/// <summary>
/// Самоподписанный сертификат службы (ADR-0005 п. 1). Создаётся при первом запуске и больше не меняется:
/// ТСД закрепляет его по отпечатку SHA-256 из QR подключения, смена сертификата = переподключение всех ТСД.
/// </summary>
public sealed class CertificateStore
{
    public const string FileName = "tls.pfx";

    public X509Certificate2 Certificate { get; }

    /// <summary>SHA-256 от DER сертификата, hex в нижнем регистре (как в QR: fp=...).</summary>
    public string Sha256 { get; }

    private CertificateStore(X509Certificate2 cert)
    {
        Certificate = cert;
        Sha256 = Fingerprint(cert);
    }

    public static string Fingerprint(X509Certificate2 cert) => Convert.ToHexStringLower(SHA256.HashData(cert.RawData));

    /// <summary>Отпечаток для людей: группы по два знака через двоеточие.</summary>
    public static string Pretty(string sha256) =>
        string.Join(':', Enumerable.Range(0, sha256.Length / 2).Select(i => sha256.Substring(i * 2, 2))).ToUpperInvariant();

    public static CertificateStore LoadOrCreate(string secretsDir)
    {
        var path = Path.Combine(secretsDir, FileName);
        if (!File.Exists(path))
        {
            var tmp = path + ".tmp";
            File.WriteAllBytes(tmp, Create());
            File.Move(tmp, path);
        }
        // Ключ не эфемерный: SChannel (Kestrel на Windows) не работает с эфемерными ключами.
        var cert = X509CertificateLoader.LoadPkcs12FromFile(path, password: null);
        return new CertificateStore(cert);
    }

    private static byte[] Create()
    {
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var req = new CertificateRequest($"CN=Signa {Environment.MachineName}", key, HashAlgorithmName.SHA256);
        var san = new SubjectAlternativeNameBuilder();
        san.AddDnsName("localhost");
        san.AddDnsName(Environment.MachineName);
        san.AddIpAddress(IPAddress.Loopback);
        req.CertificateExtensions.Add(san.Build());
        req.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        req.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        req.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(
            [new Oid("1.3.6.1.5.5.7.3.1")], false)); // serverAuth
        // Адреса в сети меняются (DHCP), а ТСД проверяет отпечаток, а не имя: SAN — только для удобства браузера.
        var now = DateTimeOffset.UtcNow;
        using var cert = req.CreateSelfSigned(now.AddDays(-1), now.AddYears(20)); // до 2050: UTCTime, без сюрпризов в старых TLS-стеках Android
        return cert.Export(X509ContentType.Pkcs12);
    }
}
