using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Security.Cryptography;
using System.Text;

namespace Signa.Service.Security;

/// <summary>
/// Пароль на веб-панель (ADR-0011): один на службу. Хранится медленным хешем в папке секретов, а не в таблице setting:
/// она уходит на ТСД при синхронизации, и вход должен работать, когда база не поднялась.
/// Вход — cookie со сроком и подписью; ключ подписи получен из файла пароля, поэтому смена пароля закрывает все входы.
/// Файл читается при каждой проверке: забытый пароль сбрасывают удалением файла, без перезапуска службы.
/// </summary>
public sealed class PanelPassword(string secretsDir, TimeProvider? time = null)
{
    public const string FileName = "panel.pwd";
    public const string Cookie = "signa_panel";
    public const int MinLength = 6;
    public const int MaxLength = 100;
    public static readonly TimeSpan SessionLife = TimeSpan.FromDays(30);
    private const int Iterations = 210_000;
    private const int FreeAttempts = 5;
    private static readonly TimeSpan LockTime = TimeSpan.FromMinutes(1);

    private readonly TimeProvider _time = time ?? TimeProvider.System;
    private readonly ConcurrentDictionary<IPAddress, (int Count, DateTimeOffset Last)> _failed = new();
    private readonly Lock _write = new();

    public string FilePath { get; } = Path.Combine(secretsDir, FileName);

    public bool IsSet => File.Exists(FilePath);

    public static bool IsAcceptable(string? password) => password is { Length: >= MinLength and <= MaxLength };

    /// <summary>Первый пароль: false — его уже кто-то задал.</summary>
    public bool TrySetFirst(string password)
    {
        lock (_write)
        {
            if (IsSet) return false;
            Write(password);
            return true;
        }
    }

    public void Set(string password)
    {
        lock (_write) Write(password);
    }

    private void Write(string password)
    {
        var tmp = FilePath + ".tmp";
        File.WriteAllText(tmp, PinHash.Hash(password, Iterations));
        File.Move(tmp, FilePath, overwrite: true);
    }

    /// <summary>Перебор: после 5 ошибок подряд с одного адреса — минута ожидания.</summary>
    public bool IsLocked(IPAddress? from) =>
        from != null && _failed.TryGetValue(from, out var f) && f.Count >= FreeAttempts && _time.GetUtcNow() - f.Last < LockTime;

    public bool Verify(string password, IPAddress? from)
    {
        if (IsLocked(from)) return false;
        var ok = password.Length <= MaxLength && Stored() is { } s && PinHash.Verify(password, s);
        if (from == null) return ok;
        if (ok) _failed.TryRemove(from, out _);
        else
        {
            var now = _time.GetUtcNow();
            // Ожидание прошло — счёт начинается заново.
            _failed.AddOrUpdate(from, (1, now), (_, f) => (f.Count >= FreeAttempts && now - f.Last >= LockTime ? 1 : f.Count + 1, now));
        }
        return ok;
    }

    public string? NewToken()
    {
        if (Stored() is not { } s) return null;
        var until = (_time.GetUtcNow() + SessionLife).ToUnixTimeSeconds().ToString(CultureInfo.InvariantCulture);
        return until + "." + Sign(s, until);
    }

    public bool IsValidToken(string? token)
    {
        if (token is not { Length: < 200 }) return false;
        var dot = token.IndexOf('.');
        if (dot <= 0 || !long.TryParse(token.AsSpan(0, dot), NumberStyles.None, CultureInfo.InvariantCulture, out var until)
            || until <= _time.GetUtcNow().ToUnixTimeSeconds() || Stored() is not { } s) return false;
        return CryptographicOperations.FixedTimeEquals(
            Encoding.ASCII.GetBytes(Sign(s, token[..dot])), Encoding.ASCII.GetBytes(token[(dot + 1)..]));
    }

    private static string Sign(string stored, string until) => Convert.ToHexStringLower(
        HMACSHA256.HashData(SHA256.HashData(Encoding.UTF8.GetBytes(stored)), Encoding.UTF8.GetBytes("signa-panel|" + until)));

    private string? Stored()
    {
        try { return File.ReadAllText(FilePath).Trim() is { Length: > 0 } s ? s : null; }
        catch (IOException) { return null; }
        catch (UnauthorizedAccessException) { return null; }
    }
}
