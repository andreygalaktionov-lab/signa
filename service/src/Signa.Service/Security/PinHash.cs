using System.Security.Cryptography;
using System.Text;

namespace Signa.Service.Security;

/// <summary>
/// PIN кладовщика — медленный хеш PBKDF2-HMAC-SHA256: <c>pbkdf2$&lt;итераций&gt;$&lt;соль base64&gt;$&lt;хеш base64&gt;</c>
/// (data-model.md: pin_hash). Тот же формат проверяет ТСД без сети (app: uz.signa.tsd.data.Pin) — менять оба места вместе.
/// Бейдж — SHA-256 hex кода с карточки (не секрет, ТСД ищет по нему индексом).
/// </summary>
public static class PinHash
{
    /// <summary>20 000 итераций: ~10–20 мс на старом ТСД (Urovo DT40) на одну проверку; пользователей на складе — единицы.</summary>
    public const int Iterations = 20_000;

    public static bool IsValidPin(string? pin) => pin is { Length: >= 4 and <= 6 } && pin.All(char.IsAsciiDigit);

    public static string Hash(string pin, int iterations = Iterations, byte[]? salt = null)
    {
        salt ??= RandomNumberGenerator.GetBytes(16);
        var h = Rfc2898DeriveBytes.Pbkdf2(Encoding.UTF8.GetBytes(pin), salt, iterations, HashAlgorithmName.SHA256, 32);
        return $"pbkdf2${iterations}${Convert.ToBase64String(salt)}${Convert.ToBase64String(h)}";
    }

    public static bool Verify(string pin, string? stored)
    {
        var p = stored?.Split('$');
        if (p is not { Length: 4 } || p[0] != "pbkdf2" || !int.TryParse(p[1], out var it) || it is < 1 or > 10_000_000) return false;
        try
        {
            var salt = Convert.FromBase64String(p[2]);
            var expected = Convert.FromBase64String(p[3]);
            var h = Rfc2898DeriveBytes.Pbkdf2(Encoding.UTF8.GetBytes(pin), salt, it, HashAlgorithmName.SHA256, expected.Length);
            return CryptographicOperations.FixedTimeEquals(h, expected);
        }
        catch (FormatException)
        {
            return false;
        }
    }

    public static string BadgeHash(string code) => Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(code.Trim())));
}
