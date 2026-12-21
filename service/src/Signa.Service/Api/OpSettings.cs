using System.Text.Json;
using Npgsql;

namespace Signa.Service.Api;

/// <summary>Настройки операции (docs/spec/spec-operations.md «В веб-панели службы», уровень «Операция»).</summary>
/// <param name="ManualQty">«Ручная правка количества» (set_qty): forbid — запрещена, senior — старший и администратор, all — все.</param>
/// <param name="Shortage">«Недобор» при завершении: allow — разрешить, forbid — запретить завершение.</param>
/// <param name="Foreign">«Товар не из задания»: forbid — скан не принимается, warn — принимается с предупреждением на ТСД.</param>
public sealed record OpSettings(string ManualQty, string Shortage, string Foreign)
{
    public const string ManualQtyKey = "manual_qty";
    public const string ShortageKey = "shortage";
    public const string ForeignKey = "foreign";

    public static readonly string[] ManualQtyValues = ["forbid", "senior", "all"];
    public static readonly string[] ShortageValues = ["allow", "forbid"];
    public static readonly string[] ForeignValues = ["forbid", "warn"];

    /// <summary>Операции, настройки которых показаны в панели (лайт-версия — только инвентаризация).</summary>
    public static readonly string[] Exposed = ["inventory"];

    /// <summary>
    /// Строка в setting: key = manual_qty / shortage / foreign, scope = op:&lt;вид задания&gt;, value — строка JSON. Строки нет —
    /// значение по умолчанию вида задания (<see cref="Defaults"/>). Так же их читает ТСД из sync base.
    /// </summary>
    public static string Scope(string kind) => "op:" + kind;

    /// <summary>
    /// По умолчанию. Инвентаризация: недобор разрешён (решение владельца 21.12.2026 — отступление от спецификации, где
    /// «с подтверждением»: недостача в пересчёте — нормальный результат, а не ошибка), товар не из задания — с
    /// предупреждением. Отгрузка и приёмка — по спецификации; в панели пока не показаны.
    /// </summary>
    public static OpSettings Defaults(string kind) => kind switch
    {
        "inventory" => new("senior", "allow", "warn"),
        "shipment" => new("senior", "forbid", "forbid"),
        "receipt" => new("senior", "allow", "warn"),
        _ => new("senior", "allow", "warn"),
    };

    public static string[] Values(string key) => key switch
    {
        ManualQtyKey => ManualQtyValues,
        ShortageKey => ShortageValues,
        ForeignKey => ForeignValues,
        _ => [],
    };

    /// <summary>Настройки всех видов заданий: по умолчанию + строки setting со scope op:*. Таблица маленькая — читается целиком.</summary>
    public static async Task<Dictionary<string, OpSettings>> LoadAllAsync(NpgsqlConnection c, NpgsqlTransaction? tx, CancellationToken ct)
    {
        var rows = new List<(string Key, string Scope, string Value)>();
        await using (var cmd = new NpgsqlCommand("select key, scope, value::text from setting where scope like 'op:%'", c, tx))
        await using (var r = await cmd.ExecuteReaderAsync(ct))
            while (await r.ReadAsync(ct)) rows.Add((r.GetString(0), r.GetString(1), r.GetString(2)));
        return FromRows(rows);
    }

    internal static Dictionary<string, OpSettings> FromRows(IEnumerable<(string Key, string Scope, string Value)> rows)
    {
        var map = new Dictionary<string, OpSettings>();
        foreach (var kind in new[] { "inventory", "shipment", "receipt", "collect" }) map[kind] = Defaults(kind);
        foreach (var (key, scope, value) in rows)
        {
            var kind = scope[3..];
            var cur = map.TryGetValue(kind, out var s) ? s : Defaults(kind);
            string? v;
            try { v = JsonSerializer.Deserialize<string>(value); }
            catch (JsonException) { continue; }
            if (v == null || !Values(key).Contains(v)) continue;
            map[kind] = key switch
            {
                ManualQtyKey => cur with { ManualQty = v },
                ShortageKey => cur with { Shortage = v },
                ForeignKey => cur with { Foreign = v },
                _ => cur,
            };
        }
        return map;
    }

    public static async Task<OpSettings> LoadAsync(NpgsqlConnection c, NpgsqlTransaction? tx, string kind, CancellationToken ct) =>
        (await LoadAllAsync(c, tx, ct)).TryGetValue(kind, out var s) ? s : Defaults(kind);

    /// <summary>Может ли пользователь с ролью задать количество строки (set_qty).</summary>
    public static bool CanSetQty(string manualQty, string? role) => manualQty switch
    {
        "all" => true,
        "senior" => role is "senior" or "admin",
        _ => false,
    };

    /// <summary>
    /// Сохранить настройку из панели (строка появляется при первом изменении). Запись в audit_log, если значение
    /// изменилось. ТСД получит её через sync base (rev строки setting растёт). Неизвестный ключ или значение — false.
    /// </summary>
    public static async Task<bool> SaveAsync(NpgsqlDataSource ds, string kind, string key, string value, CancellationToken ct)
    {
        if (!Values(key).Contains(value) || !Exposed.Contains(kind)) return false;
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var cmd = new NpgsqlCommand("""
            with s as (insert into setting (key, scope, value) values ($1, $2, to_jsonb($3::text))
                       on conflict (key, scope) do update set value = excluded.value where setting.value <> excluded.value returning 1)
            insert into audit_log (actor, action, details)
            select 'panel', 'setting.op', jsonb_build_object('scope', $2::text, 'key', $1::text, 'value', $3::text) from s
            """, c);
        cmd.Parameters.Add(new NpgsqlParameter { Value = key });
        cmd.Parameters.Add(new NpgsqlParameter { Value = Scope(kind) });
        cmd.Parameters.Add(new NpgsqlParameter { Value = value });
        await cmd.ExecuteNonQueryAsync(ct);
        return true;
    }
}
