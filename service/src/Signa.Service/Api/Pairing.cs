using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using Npgsql;

namespace Signa.Service.Api;

public sealed record PairRequest(string? Code, string? PublicKey, string? Model, string? Android, string? AppVersion, string? Proof = null);

public sealed record PairResponse(Guid DeviceUuid, string Name, string ServerCertSha256, DateTimeOffset ServerTime, string? Proof = null);

public sealed record PairingCode(string Code, DateTimeOffset ExpiresAt, string QrText, IReadOnlyList<string> Hosts);

/// <summary>
/// Подключение ТСД (ADR-0005): панель выдаёт одноразовый код на 10 минут и QR
/// <c>signa://pair?v=1&amp;h=&lt;host:port&gt;[,&lt;host:port&gt;…]&amp;c=&lt;код&gt;&amp;fp=&lt;sha256 сертификата&gt;</c>;
/// ТСД присылает код и открытый ключ из Android Keystore и получает свой uuid. В базе хранится только хеш кода.
/// </summary>
public sealed class Pairing
{
    public static readonly TimeSpan CodeLifetime = TimeSpan.FromMinutes(10);
    private const string Alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"; // Crockford base32: без I, L, O, U
    private const int CodeLength = 10; // 50 бит; с ограничением попыток подбор за 10 минут невозможен
    private const int MaxFailuresPerMinute = 10;

    private readonly ConcurrentDictionary<string, (int Count, DateTime Since)> _failures = new();

    public static string Normalize(string? code) =>
        new string((code ?? "").ToUpperInvariant().Where(ch => ch != '-' && ch != ' ').ToArray())
            .Replace('O', '0').Replace('I', '1').Replace('L', '1');

    public static string Hash(string code) => Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(Normalize(code))));

    /// <summary>Код для людей: две группы по 5 знаков.</summary>
    public static string Pretty(string code) => code.Length == CodeLength ? code[..5] + "-" + code[5..] : code;

    public static async Task<PairingCode> CreateCodeAsync(NpgsqlDataSource ds, IReadOnlyList<string> hosts, string certSha256, CancellationToken ct)
    {
        var code = string.Create(CodeLength, 0, (span, _) =>
        {
            for (var i = 0; i < span.Length; i++) span[i] = Alphabet[RandomNumberGenerator.GetInt32(Alphabet.Length)];
        });
        await using var c = await ds.OpenConnectionAsync(ct);
        await using (var clean = new NpgsqlCommand("delete from pairing_code where expires_at < now() - interval '1 day' and device_id is null", c))
            await clean.ExecuteNonQueryAsync(ct);
        await using var cmd = new NpgsqlCommand("insert into pairing_code (code_hash, expires_at) values ($1, now() + $2) returning expires_at", c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = Hash(code) });
        cmd.Parameters.Add(new NpgsqlParameter { Value = CodeLifetime });
        var expires = (DateTime)(await cmd.ExecuteScalarAsync(ct))!;
        var qr = $"signa://pair?v=1&h={string.Join(',', hosts)}&c={code}&fp={certSha256}";
        return new PairingCode(code, new DateTimeOffset(expires, TimeSpan.Zero), qr, hosts);
    }

    public async Task<PairResponse> PairAsync(NpgsqlDataSource ds, PairRequest req, string certSha256, string? ip, CancellationToken ct)
    {
        var who = ip ?? "?";
        if (_failures.TryGetValue(who, out var f) && f.Count >= MaxFailuresPerMinute && DateTime.UtcNow - f.Since < TimeSpan.FromMinutes(1))
            throw new ApiException(429, "too_many", "err.too_many");
        if (string.IsNullOrWhiteSpace(req.Code) && string.IsNullOrWhiteSpace(req.Proof)) throw ApiException.Validation("code", "code");
        byte[] key;
        try { key = Convert.FromBase64String(req.PublicKey ?? ""); }
        catch (FormatException) { throw ApiException.Validation("public_key", "public_key"); }
        if (!DeviceAuth.IsP256Spki(key)) throw ApiException.Validation("public_key", "public_key");

        await using var c = await ds.OpenConnectionAsync(ct);
        var hash = string.IsNullOrWhiteSpace(req.Code) ? await FindByProofAsync(c, req, certSha256, ct) ?? throw Fail(who) : Hash(req.Code);
        // Ответное доказательство: ТСД без QR ещё не знает, та ли это служба (ADR-0010).
        var reply = string.IsNullOrWhiteSpace(req.Code) ? Proof("service", hash, certSha256, req.PublicKey!) : null;
        await using var tx = await c.BeginTransactionAsync(ct);
        await using var find = new NpgsqlCommand("""
            select p.id, p.used_at is not null, p.expires_at > now(), d.uuid, d.name, d.public_key
            from pairing_code p left join device d on d.id = p.device_id
            where p.code_hash = $1 for update of p
            """, c, tx);
        find.Parameters.Add(new NpgsqlParameter { Value = hash });
        long codeId;
        await using (var r = await find.ExecuteReaderAsync(ct))
        {
            if (!await r.ReadAsync(ct)) throw Fail(who);
            codeId = r.GetInt64(0);
            var used = r.GetBoolean(1);
            var alive = r.GetBoolean(2);
            if (used)
            {
                // Ответ на первый pair потерялся, ТСД повторяет с тем же кодом и тем же ключом — то же устройство.
                if (alive && !r.IsDBNull(3) && r.GetFieldValue<byte[]>(5).AsSpan().SequenceEqual(key))
                    return new PairResponse(r.GetGuid(3), r.GetString(4), certSha256, DateTimeOffset.UtcNow, reply);
                throw Fail(who);
            }
            if (!alive) throw Fail(who);
        }

        await using var ins = new NpgsqlCommand("""
            with d as (
                insert into device (name, public_key, model, android, app_version, last_seen, last_ip)
                values ('ТСД-' || (select count(*) + 1 from device), $1, $2, $3, $4, now(), $5)
                returning id, uuid, name)
            update pairing_code p set used_at = now(), device_id = d.id from d where p.id = $6
            returning d.uuid, d.name
            """, c, tx);
        ins.Parameters.Add(new NpgsqlParameter { Value = key });
        ins.Parameters.Add(Text(req.Model));
        ins.Parameters.Add(Text(req.Android));
        ins.Parameters.Add(Text(req.AppVersion));
        ins.Parameters.Add(Text(ip));
        ins.Parameters.Add(new NpgsqlParameter { Value = codeId });
        Guid uuid;
        string name;
        await using (var r = await ins.ExecuteReaderAsync(ct))
        {
            await r.ReadAsync(ct);
            uuid = r.GetGuid(0);
            name = r.GetString(1);
        }
        await tx.CommitAsync(ct);
        _failures.TryRemove(who, out _);
        return new PairResponse(uuid, name, certSha256, DateTimeOffset.UtcNow, reply);
    }

    /// <summary>HMAC-SHA256 от «кто, отпечаток сертификата, ключ ТСД» на хеше кода (ADR-0010, uz.signa.tsd.net.PairingCode).</summary>
    public static string Proof(string who, string codeHash, string certSha256, string publicKey) =>
        Convert.ToHexStringLower(HMACSHA256.HashData(Encoding.UTF8.GetBytes(codeHash), Encoding.UTF8.GetBytes($"{who}\n{certSha256}\n{publicKey}")));

    private static async Task<string?> FindByProofAsync(NpgsqlConnection c, PairRequest req, string certSha256, CancellationToken ct)
    {
        await using var cmd = new NpgsqlCommand("select code_hash from pairing_code where expires_at > now()", c);
        await using var r = await cmd.ExecuteReaderAsync(ct);
        var given = Encoding.UTF8.GetBytes(req.Proof!);
        while (await r.ReadAsync(ct))
            if (CryptographicOperations.FixedTimeEquals(given, Encoding.UTF8.GetBytes(Proof("device", r.GetString(0), certSha256, req.PublicKey!))))
                return r.GetString(0);
        return null;
    }

    private ApiException Fail(string who)
    {
        _failures.AddOrUpdate(who, _ => (1, DateTime.UtcNow),
            (_, v) => DateTime.UtcNow - v.Since > TimeSpan.FromMinutes(1) ? (1, DateTime.UtcNow) : (v.Count + 1, v.Since));
        return new ApiException(410, "pairing_expired", "err.pairing_expired");
    }

    private static NpgsqlParameter Text(string? s) => new()
    {
        Value = string.IsNullOrWhiteSpace(s) ? DBNull.Value : s.Length > 200 ? s[..200] : s,
        NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text,
    };

    /// <summary>
    /// Адреса службы для QR: адрес, по которому открыта панель (если это не localhost), затем IPv4 адреса сетевых
    /// интерфейсов — сначала локальная сеть, потом VPN (100.64/10). ТСД пробует их по порядку. Не больше четырёх.
    /// Панель, открытая через localhost (ярлык «Signa» в меню «Пуск»), получает только адреса интерфейсов.
    /// </summary>
    public static IReadOnlyList<string> ServiceHosts(string? panelHost, int apiPort) =>
        LanHosts(panelHost).Select(h => h + ":" + apiPort).ToList();

    /// <summary>То же без порта: для QR скачивания приложения с порта панели.</summary>
    public static IReadOnlyList<string> LanHosts(string? panelHost)
    {
        var list = new List<string>();
        if (!string.IsNullOrEmpty(panelHost) && !panelHost.Equals("localhost", StringComparison.OrdinalIgnoreCase)
            && !(IPAddress.TryParse(panelHost, out var pip) && IPAddress.IsLoopback(pip)))
            list.Add(panelHost);
        var ips = new List<IPAddress>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                ips.AddRange(ni.GetIPProperties().UnicastAddresses.Select(a => a.Address)
                    .Where(a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a)
                                && !a.ToString().StartsWith("169.254.", StringComparison.Ordinal)));
            }
        }
        catch (NetworkInformationException)
        {
        }
        foreach (var ip in ips.OrderBy(Rank))
        {
            var s = ip.ToString();
            if (!list.Contains(s)) list.Add(s);
        }
        return list.Take(4).ToList();
    }

    private static int Rank(IPAddress ip)
    {
        var b = ip.GetAddressBytes();
        if (b[0] == 192 && b[1] == 168) return 0;
        if (b[0] == 10) return 1;
        if (b[0] == 172 && b[1] is >= 16 and <= 31) return 2;
        if (b[0] == 100 && b[1] is >= 64 and <= 127) return 3;
        return 4;
    }
}
