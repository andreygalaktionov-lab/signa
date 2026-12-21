using System.Text.Json;
using Npgsql;

namespace Signa.Data;

/// <summary>
/// Часовой пояс склада (настройка warehouse.timezone, по умолчанию Asia/Tashkent). Время в базе — UTC; людям (панель,
/// выгрузки) оно показывается в поясе склада, а не в поясе сервера и не в поясе ТСД (ТСД бывают привезены из другой страны).
/// </summary>
public static class WarehouseTime
{
    public const string SettingKey = "warehouse.timezone";
    public const string DefaultZone = "Asia/Tashkent";

    public static TimeZoneInfo Default { get; } = Find(DefaultZone) ?? TimeZoneInfo.CreateCustomTimeZone(DefaultZone, TimeSpan.FromHours(5), DefaultZone, DefaultZone);

    /// <summary>IANA-идентификатор («Asia/Tashkent») или идентификатор Windows; null — неизвестен.</summary>
    public static TimeZoneInfo? Find(string? id)
    {
        if (string.IsNullOrWhiteSpace(id)) return null;
        return TimeZoneInfo.TryFindSystemTimeZoneById(id.Trim(), out var tz) ? tz : null;
    }

    public static async Task<TimeZoneInfo> LoadAsync(NpgsqlConnection c, CancellationToken ct = default)
    {
        await using var cmd = new NpgsqlCommand("select value::text from setting where key = $1 and scope = 'global'", c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = SettingKey });
        var json = await cmd.ExecuteScalarAsync(ct) as string;
        return Find(Parse(json)) ?? Default;
    }

    public static async Task SaveAsync(NpgsqlConnection c, string zoneId, CancellationToken ct = default)
    {
        await using var cmd = new NpgsqlCommand("""
            insert into setting (key, scope, value) values ($1, 'global', $2::jsonb)
            on conflict (key, scope) do update set value = excluded.value
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = SettingKey });
        cmd.Parameters.Add(new NpgsqlParameter { Value = JsonSerializer.Serialize(zoneId) });
        await cmd.ExecuteNonQueryAsync(ct);
    }

    private static string? Parse(string? json)
    {
        if (json == null) return null;
        try { return JsonSerializer.Deserialize<string>(json); }
        catch (JsonException) { return null; }
    }

    public static DateTime ToZone(DateTime utc, TimeZoneInfo zone) =>
        TimeZoneInfo.ConvertTimeFromUtc(DateTime.SpecifyKind(utc, DateTimeKind.Utc), zone);

    /// <summary>Смещение пояса сейчас: «+05:00».</summary>
    public static string Offset(TimeZoneInfo zone)
    {
        var o = zone.GetUtcOffset(DateTime.UtcNow);
        return (o < TimeSpan.Zero ? "-" : "+") + o.ToString(@"hh\:mm", System.Globalization.CultureInfo.InvariantCulture);
    }
}
