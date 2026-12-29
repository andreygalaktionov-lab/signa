using System.Globalization;
using System.Text;
using Npgsql;

namespace Signa.Data.Sync;

/// <summary>
/// Курсор синхронизации (ADR-0006): номер транзакции (xid8) и rev последней отданной строки.
/// Для ТСД — непрозрачная строка «xid-rev»; оба числа монотонны, время не участвует.
/// </summary>
public readonly record struct SyncCursor(ulong Xid, long Rev) : IComparable<SyncCursor>
{
    public static readonly SyncCursor Start = new(0, 0);

    public override string ToString() => string.Create(CultureInfo.InvariantCulture, $"{Xid}-{Rev}");

    public static bool TryParse(string? s, out SyncCursor cursor)
    {
        cursor = Start;
        if (string.IsNullOrEmpty(s) || s == "0") return true; // первый запрос
        var dash = s.IndexOf('-');
        if (dash <= 0
            || !ulong.TryParse(s.AsSpan(0, dash), NumberStyles.None, CultureInfo.InvariantCulture, out var x)
            || !long.TryParse(s.AsSpan(dash + 1), NumberStyles.None, CultureInfo.InvariantCulture, out var r))
            return false;
        cursor = new SyncCursor(x, r);
        return true;
    }

    public int CompareTo(SyncCursor other) => Xid != other.Xid ? Xid.CompareTo(other.Xid) : Rev.CompareTo(other.Rev);
}

/// <summary>Изменённая строка: таблица, id и rev (по rev читатель понимает, какое это состояние строки).</summary>
public readonly record struct ChangeRef(string Table, long Id, long Rev);

public sealed record ChangePage(IReadOnlyList<ChangeRef> Changes, SyncCursor Next, bool HasMore);

/// <summary>
/// Чтение изменений после курсора без пропусков при параллельных писателях (ADR-0006).
/// Отдаются только строки транзакций с номером меньше самой старой незавершённой (pg_snapshot_xmin): всё, что ещё
/// может закоммититься, получит номер не меньше этой границы. Порядок — (rev_xid, rev), общий для всех таблиц.
/// Один SQL-запрос на порцию, по индексу (rev_xid, rev) каждой таблицы.
/// </summary>
public static class ChangeFeed
{
    /// <summary>Таблицы с rev и rev_xid (миграции 0002, 0003).</summary>
    public static readonly IReadOnlyList<string> Tables =
    [
        "warehouse", "item", "item_variant", "package", "barcode", "series",
        "app_user", "task", "setting", "scanner_preset", "unknown_barcode",
    ];

    public const int MaxLimit = 5000;

    /// <summary>
    /// После восстановления из копии (ADR-0011): отметки изменений принадлежат прежней базе. На другом компьютере счётчик
    /// транзакций начинается заново, все строки оказались бы «из будущего», и ТСД молча не получили бы ничего. Все строки
    /// помечаются изменёнными сейчас: ТСД загрузят справочник заново.
    /// </summary>
    public static async Task ResetAsync(NpgsqlDataSource ds, CancellationToken ct = default)
    {
        await using (var c = await ds.OpenConnectionAsync(ct))
        await using (var tx = await c.BeginTransactionAsync(ct))
        {
            // replica — без триггеров: rev (порядок изменений) остаётся прежним.
            var sql = "set local session_replication_role = replica;" + string.Concat(Tables.Select(t => $"update {t} set rev_xid = pg_current_xact_id();"));
            await using (var cmd = new NpgsqlCommand(sql, c, tx) { CommandTimeout = 600 }) await cmd.ExecuteNonQueryAsync(ct);
            await tx.CommitAsync(ct);
        }
        await using var analyze = ds.CreateCommand("analyze");
        analyze.CommandTimeout = 600;
        await analyze.ExecuteNonQueryAsync(ct);
    }

    public static async Task<ChangePage> ReadAsync(
        NpgsqlConnection connection, SyncCursor since, int limit,
        IReadOnlyCollection<string>? tables = null, CancellationToken ct = default)
    {
        if (limit is < 1 or > MaxLimit) throw new ArgumentOutOfRangeException(nameof(limit));
        var list = tables ?? Tables;
        if (list.Count == 0 || list.Any(t => !Tables.Contains(t)))
            throw new ArgumentException("Unknown table in change feed request", nameof(tables));

        // Граница и строки — в одном запросе, значит в одном снимке: всё, что ниже границы, в этом снимке уже видно.
        var sb = new StringBuilder("with h as (select pg_snapshot_xmin(pg_current_snapshot()) as hi, $1::xid8 > pg_snapshot_xmax(pg_current_snapshot()) as foreign_cursor) select h.hi::text, u.t, u.id, u.x::text, u.rev, h.foreign_cursor from h left join lateral (");
        var first = true;
        foreach (var t in list)
        {
            if (!first) sb.Append(" union all ");
            first = false;
            sb.Append("(select '").Append(t).Append("' as t, id, rev_xid as x, rev from ").Append(t)
              .Append(" where (rev_xid, rev) > (case when h.foreign_cursor then '0'::xid8 else $1::xid8 end, case when h.foreign_cursor then 0 else $2 end) and rev_xid < h.hi order by rev_xid, rev limit $3)");
        }
        sb.Append(" order by x, rev limit $3) u on true order by u.x, u.rev");

        await using var cmd = new NpgsqlCommand(sb.ToString(), connection);
        cmd.Parameters.Add(new NpgsqlParameter { Value = since.Xid.ToString(CultureInfo.InvariantCulture) });
        cmd.Parameters.Add(new NpgsqlParameter { Value = since.Rev });
        cmd.Parameters.Add(new NpgsqlParameter { Value = limit + 1 });

        var changes = new List<ChangeRef>(Math.Min(limit + 1, 1024));
        ulong hi = 0, lastXid = 0;
        var foreign = false; // курсор от другой базы (ADR-0011): отдаём всё сначала
        await using (var r = await cmd.ExecuteReaderAsync(ct))
        {
            while (await r.ReadAsync(ct))
            {
                hi = ulong.Parse(r.GetString(0), CultureInfo.InvariantCulture);
                foreign = r.GetBoolean(5);
                if (r.IsDBNull(1)) break; // изменений нет
                if (changes.Count == limit) return new ChangePage(changes, new SyncCursor(lastXid, changes[^1].Rev), true);
                lastXid = ulong.Parse(r.GetString(3), CultureInfo.InvariantCulture);
                changes.Add(new ChangeRef(r.GetString(1), r.GetInt64(2), r.GetInt64(4)));
            }
        }
        // Всё ниже границы отдано: следующий запрос начнётся с неё (курсор не уходит назад, если граница не сдвинулась).
        var next = new SyncCursor(hi, 0);
        if (!foreign && next.CompareTo(since) < 0) next = since;
        return new ChangePage(changes, next, false);
    }
}
