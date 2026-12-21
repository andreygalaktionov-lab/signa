using System.Globalization;
using Npgsql;
using Signa.Data;

namespace Signa.Service.Panel;

/// <summary>Время в панели — в часовом поясе склада (warehouse.timezone). Пояс читается из базы не чаще раза в 30 с.</summary>
public static class PanelTime
{
    private static readonly TimeSpan Ttl = TimeSpan.FromSeconds(30);
    private static volatile Holder _current = new(WarehouseTime.Default, DateTime.MinValue);

    private sealed record Holder(TimeZoneInfo Zone, DateTime LoadedAt);

    public static TimeZoneInfo Zone => _current.Zone;

    public static async Task<TimeZoneInfo> RefreshAsync(NpgsqlDataSource ds, CancellationToken ct)
    {
        var h = _current;
        if (DateTime.UtcNow - h.LoadedAt < Ttl) return h.Zone;
        await using var c = await ds.OpenConnectionAsync(ct);
        var zone = await WarehouseTime.LoadAsync(c, ct);
        _current = new Holder(zone, DateTime.UtcNow);
        return zone;
    }

    public static void Invalidate() => _current = new Holder(_current.Zone, DateTime.MinValue);

    public static string Format(DateTimeOffset t) =>
        TimeZoneInfo.ConvertTime(t, Zone).ToString("dd.MM.yyyy HH:mm", CultureInfo.InvariantCulture);

    public static string Format(DateTime utc) => Format(new DateTimeOffset(DateTime.SpecifyKind(utc, DateTimeKind.Utc)));
}
