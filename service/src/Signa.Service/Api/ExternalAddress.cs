using System.Globalization;
using System.Net;
using System.Text.RegularExpressions;
using Npgsql;
using Signa.Service.Security;

namespace Signa.Service.Api;

/// <summary>
/// Внешний адрес службы: ТСД работает через мобильный интернет (белый IP, на роутере открыт порт API). Хранится в setting —
/// подключённые ТСД получают его обычной синхронизацией, новые — ещё и в QR. Пусто — работа только в сети склада.
/// </summary>
public static partial class ExternalAddress
{
    public const string Key = "external_address";

    /// <summary>
    /// «адрес» или «адрес:порт» → «адрес:порт»; пусто → "". Ошибка — ключ текста панели: адрес локальной сети из интернета
    /// не виден, и человек долго искал бы причину.
    /// </summary>
    public static (string? Value, string? Error) Parse(string? text, int apiPort)
    {
        var s = (text ?? "").Trim();
        if (s.Length == 0) return ("", null);
        if (s.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) s = s[8..];
        s = s.TrimEnd('/');
        var port = apiPort;
        var colon = s.LastIndexOf(':');
        if (colon >= 0)
        {
            if (!int.TryParse(s[(colon + 1)..], NumberStyles.None, CultureInfo.InvariantCulture, out port) || port is < 1 or > 65535) return (null, "ext.bad");
            s = s[..colon];
        }
        if (s.Length > 253 || !HostName().IsMatch(s) || s.Equals("localhost", StringComparison.OrdinalIgnoreCase)) return (null, "ext.bad");
        // Только цифры и точки — это IPv4, и он должен быть полным: «10.1» система поняла бы как 10.0.0.1.
        if (s.All(c => char.IsAsciiDigit(c) || c == '.'))
        {
            if (s.Split('.').Length != 4 || !IPAddress.TryParse(s, out var ip)) return (null, "ext.bad");
            if (NetworkFilter.IsLocalNetwork(ip)) return (null, "ext.local");
        }
        return ($"{s.ToLowerInvariant()}:{port.ToString(CultureInfo.InvariantCulture)}", null);
    }

    public static async Task<string> LoadAsync(NpgsqlDataSource ds, CancellationToken ct)
    {
        await using var cmd = ds.CreateCommand("select value #>> '{}' from setting where key = $1 and scope = 'global'");
        cmd.Parameters.Add(new NpgsqlParameter { Value = Key });
        return await cmd.ExecuteScalarAsync(ct) as string ?? "";
    }

    /// <summary>Пустое значение тоже сохраняется строкой: так ТСД узнают, что адрес убрали.</summary>
    public static async Task SaveAsync(NpgsqlDataSource ds, string value, CancellationToken ct)
    {
        await using var cmd = ds.CreateCommand("""
            insert into setting (key, scope, value) values ($1, 'global', to_jsonb($2::text))
            on conflict (key, scope) do update set value = excluded.value where setting.value <> excluded.value
            """);
        cmd.Parameters.Add(new NpgsqlParameter { Value = Key });
        cmd.Parameters.Add(new NpgsqlParameter { Value = value });
        await cmd.ExecuteNonQueryAsync(ct);
    }

    [GeneratedRegex(@"^[A-Za-z0-9]([A-Za-z0-9\-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9\-]*[A-Za-z0-9])?)+$", RegexOptions.CultureInvariant)]
    private static partial Regex HostName();
}
