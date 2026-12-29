using System.Collections.Concurrent;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using Microsoft.AspNetCore.Http.Features;
using Npgsql;

namespace Signa.Service.Api;

/// <summary>Устройство, подписавшее запрос, и тело запроса (подпись считается по его байтам).</summary>
public sealed record DeviceContext(long Id, Guid Uuid, string Name, byte[] Body);

/// <summary>
/// Подпись запроса ключом устройства (ADR-0005 п. 2, ADR-0007):
/// <c>X-Signa-Sig = base64(ECDSA_P256_SHA256(METHOD \n PATH?QUERY \n SEQ \n hex(sha256(body))))</c>.
/// PATH?QUERY — ровно как в строке запроса HTTP (в процентной кодировке). Подпись — DER (как отдаёт Android Keystore)
/// или 64 байта r‖s. seq — монотонный номер запроса устройства; принимается seq больше последнего или ещё не
/// встречавшийся в окне 64 последних номеров (параллельные запросы одного ТСД). Один SQL-запрос на проверку.
/// </summary>
public sealed class DeviceAuth
{
    public const string DeviceHeader = "X-Signa-Device";
    public const string SeqHeader = "X-Signa-Seq";
    public const string SigHeader = "X-Signa-Sig";
    public const int SeqWindow = 64;
    public const int MaxBody = 4 * 1024 * 1024;

    private readonly ConcurrentDictionary<Guid, (long Id, byte[] Key)> _keys = new();

    /// <summary>Строка, которую подписывает устройство.</summary>
    public static string Canonical(string method, string pathAndQuery, long seq, ReadOnlySpan<byte> body) =>
        string.Create(CultureInfo.InvariantCulture,
            $"{method.ToUpperInvariant()}\n{pathAndQuery}\n{seq}\n{Convert.ToHexStringLower(SHA256.HashData(body))}");

    public static bool Verify(byte[] publicKeySpki, string canonical, byte[] signature)
    {
        try
        {
            using var ecdsa = ECDsa.Create();
            ecdsa.ImportSubjectPublicKeyInfo(publicKeySpki, out _);
            var format = signature.Length == 64 ? DSASignatureFormat.IeeeP1363FixedFieldConcatenation : DSASignatureFormat.Rfc3279DerSequence;
            return ecdsa.VerifyData(Encoding.UTF8.GetBytes(canonical), signature, HashAlgorithmName.SHA256, format);
        }
        catch (CryptographicException)
        {
            return false;
        }
    }

    /// <summary>Ключ P-256 в формате SubjectPublicKeyInfo (DER) — как его отдаёт Android: PublicKey.getEncoded().</summary>
    public static bool IsP256Spki(byte[] spki)
    {
        try
        {
            using var ecdsa = ECDsa.Create();
            ecdsa.ImportSubjectPublicKeyInfo(spki, out var read);
            return read == spki.Length && ecdsa.KeySize == 256
                   && ecdsa.ExportParameters(false).Curve.Oid.Value == ECCurve.NamedCurves.nistP256.Oid.Value;
        }
        catch (CryptographicException)
        {
            return false;
        }
    }

    public void Forget(Guid device) => _keys.TryRemove(device, out _);

    /// <summary>База восстановлена из копии: подключённые устройства могли стать другими.</summary>
    public void ForgetAll() => _keys.Clear();

    public async Task<DeviceContext> AuthenticateAsync(HttpContext http, NpgsqlDataSource ds)
    {
        var h = http.Request.Headers;
        if (!Guid.TryParse(h[DeviceHeader].ToString(), out var uuid)
            || !long.TryParse(h[SeqHeader].ToString(), NumberStyles.None, CultureInfo.InvariantCulture, out var seq) || seq < 1)
            throw BadSignature();
        byte[] sig;
        try { sig = Convert.FromBase64String(h[SigHeader].ToString()); }
        catch (FormatException) { throw BadSignature(); }

        var body = await ReadBodyAsync(http);
        var target = http.Features.Get<IHttpRequestFeature>()?.RawTarget is { Length: > 0 } raw
            ? raw
            : http.Request.Path.ToUriComponent() + http.Request.QueryString.ToUriComponent();

        await using var c = await ds.OpenConnectionAsync(http.RequestAborted);
        if (!_keys.TryGetValue(uuid, out var key))
        {
            await using var q = new NpgsqlCommand("select id, public_key from device where uuid = $1", c);
            q.Parameters.Add(new NpgsqlParameter { Value = uuid });
            await using var r = await q.ExecuteReaderAsync(http.RequestAborted);
            if (!await r.ReadAsync(http.RequestAborted))
                throw new ApiException(401, "device_unknown", "err.device_unknown");
            key = (r.GetInt64(0), r.GetFieldValue<byte[]>(1));
            _keys[uuid] = key;
        }
        if (!Verify(key.Key, Canonical(http.Request.Method, target, seq, body), sig)) throw BadSignature();

        // Подпись верна — сдвигаем окно seq. Отключение устройства действует сразу: state проверяется здесь, а не в кэше.
        await using var cmd = new NpgsqlCommand($"""
            update device set
                last_seq = greatest(last_seq, $2),
                seq_window = case when $2 > last_seq
                                  then (case when $2 - last_seq >= {SeqWindow} then 0::bigint else seq_window << ($2 - last_seq)::int end) | 1
                                  else seq_window | (1::bigint << (last_seq - $2)::int) end,
                last_seen = now(), last_ip = $3
            where id = $1 and state = 'active'
              and ($2 > last_seq or (last_seq - $2 < {SeqWindow} and (seq_window & (1::bigint << (last_seq - $2)::int)) = 0))
            returning name
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = key.Id });
        cmd.Parameters.Add(new NpgsqlParameter { Value = seq });
        cmd.Parameters.Add(new NpgsqlParameter { Value = (object?)http.Connection.RemoteIpAddress?.ToString() ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text });
        if (await cmd.ExecuteScalarAsync(http.RequestAborted) is string name) return new DeviceContext(key.Id, uuid, name, body);

        await using var st = new NpgsqlCommand("select state from device where id = $1", c);
        st.Parameters.Add(new NpgsqlParameter { Value = key.Id });
        var state = await st.ExecuteScalarAsync(http.RequestAborted) as string;
        throw state == "active"
            ? new ApiException(401, "replay", "err.replay")
            : new ApiException(403, "device_disabled", "err.device_disabled");
    }

    private static ApiException BadSignature() => new(401, "bad_signature", "err.bad_signature");

    internal static async Task<byte[]> ReadBodyAsync(HttpContext http)
    {
        if (http.Request.ContentLength > MaxBody) throw ApiException.Validation("body_too_large");
        using var ms = new MemoryStream();
        var buf = new byte[16 * 1024];
        int n;
        while ((n = await http.Request.Body.ReadAsync(buf, http.RequestAborted)) > 0)
        {
            if (ms.Length + n > MaxBody) throw ApiException.Validation("body_too_large");
            ms.Write(buf, 0, n);
        }
        return ms.ToArray();
    }
}
