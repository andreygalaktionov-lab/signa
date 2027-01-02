using System.Text.Json;
using Npgsql;

namespace Signa.Service.Api;

/// <summary>Настройки операции (docs/spec/spec-operations.md «В веб-панели службы», уровень «Операция»).</summary>
/// <param name="ManualQty">«Ручная правка количества» (set_qty): forbid — запрещена, all — все. Прежнее значение senior (до ADR-0009) читается как значение по умолчанию.</param>
/// <param name="Shortage">«Недобор» при завершении: allow — разрешить, forbid — запретить завершение.</param>
/// <param name="Foreign">«Товар не из задания»: forbid — скан не принимается, warn — принимается с предупреждением на ТСД.</param>
/// <param name="Over">«Перебор»: forbid — больше плана не принимается и не завершается, warn — принимается с предупреждением.</param>
/// <param name="Comment">«Комментарий при завершении»: on — ТСД предлагает его ввести (не обязательно).</param>
public sealed record OpSettings(string ManualQty, string Shortage, string Foreign, string Over = "warn", string Comment = "off")
{
    public const string ManualQtyKey = "manual_qty";
    public const string ShortageKey = "shortage";
    public const string ForeignKey = "foreign";
    public const string OverKey = "over";
    public const string CommentKey = "comment";
    /// <summary>Показывать в панели экспертные настройки (global). На ТСД не влияет.</summary>
    public const string ExpertKey = "op.expert";

    public static readonly string[] ManualQtyValues = ["forbid", "all"];
    public static readonly string[] ShortageValues = ["allow", "forbid"];
    public static readonly string[] ForeignValues = ["forbid", "warn"];
    public static readonly string[] OverValues = ["forbid", "warn"];
    public static readonly string[] CommentValues = ["off", "on"];

    /// <summary>Операции, настройки которых показаны в панели (экспертный уровень).</summary>
    public static readonly string[] Exposed = ["shipment", "receipt", "inventory"];

    /// <summary>Отгрузка и приёмка: один документ — один ТСД, план обязателен, перебор ограничивает настройка (ADR-0013, ADR-0014).</summary>
    public static bool OneDevice(string? kind) => kind is "shipment" or "receipt";

    /// <summary>То же для SQL: <c>kind in (…)</c>.</summary>
    public const string OneDeviceSql = "('shipment', 'receipt')";

    /// <summary>Настройки операции, которые можно менять в панели.</summary>
    public static string[] Keys(string kind) => kind switch
    {
        "shipment" => [OverKey, ShortageKey, CommentKey, ManualQtyKey],
        "receipt" => [OverKey, ForeignKey, ShortageKey, CommentKey, ManualQtyKey],
        "inventory" => [ManualQtyKey, ShortageKey, ForeignKey],
        _ => [],
    };

    public string Get(string key) => key switch
    {
        ManualQtyKey => ManualQty,
        ShortageKey => Shortage,
        ForeignKey => Foreign,
        OverKey => Over,
        CommentKey => Comment,
        _ => "",
    };

    /// <summary>
    /// Строка в setting: key = manual_qty / shortage / foreign, scope = op:&lt;вид задания&gt;, value — строка JSON. Строки нет —
    /// значение по умолчанию вида задания (<see cref="Defaults"/>). Так же их читает ТСД из sync base.
    /// </summary>
    public static string Scope(string kind) => "op:" + kind;

    /// <summary>
    /// По умолчанию. Инвентаризация: недобор разрешён (решение владельца 21.12.2026 — отступление от спецификации, где
    /// «с подтверждением»: недостача в пересчёте — нормальный результат, а не ошибка), товар не из задания — с
    /// предупреждением, количество правят все (ADR-0009: роли «Старший» нет). Отгрузка — ADR-0013: перебор и чужой товар запрещены, недобор — после подтверждения сводки.
    /// Приёмка — ADR-0014: лишнее и товар не из документа принимаются с предупреждением.
    /// </summary>
    public static OpSettings Defaults(string kind) => kind switch
    {
        "inventory" => new("all", "allow", "warn"),
        "shipment" => new("all", "allow", "forbid", "forbid"),
        "receipt" => new("all", "allow", "warn"),
        _ => new("all", "allow", "warn"),
    };

    public static string[] Values(string key) => key switch
    {
        ManualQtyKey => ManualQtyValues,
        ShortageKey => ShortageValues,
        ForeignKey => ForeignValues,
        OverKey => OverValues,
        CommentKey => CommentValues,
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
                OverKey => cur with { Over = v },
                CommentKey => cur with { Comment = v },
                _ => cur,
            };
        }
        return map;
    }

    public static async Task<OpSettings> LoadAsync(NpgsqlConnection c, NpgsqlTransaction? tx, string kind, CancellationToken ct) =>
        (await LoadAllAsync(c, tx, ct)).TryGetValue(kind, out var s) ? s : Defaults(kind);

    /// <summary>Можно ли задать количество строки (set_qty). От роли не зависит (ADR-0009).</summary>
    public static bool CanSetQty(string manualQty) => manualQty == "all";

    /// <summary>
    /// Сохранить настройку из панели (строка появляется при первом изменении). Запись в audit_log, если значение
    /// изменилось. ТСД получит её через sync base (rev строки setting растёт). Неизвестный ключ или значение — false.
    /// </summary>
    public static async Task<bool> SaveAsync(NpgsqlDataSource ds, string kind, string key, string value, CancellationToken ct)
    {
        if (!Keys(kind).Contains(key) || !Values(key).Contains(value)) return false;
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

    /// <summary>
    /// Экспертный уровень включён — или какая-то настройка отличается от стандартной: действующее отличие не должно быть скрыто.
    /// </summary>
    public static async Task<bool> ExpertAsync(NpgsqlDataSource ds, Dictionary<string, OpSettings> ops, CancellationToken ct)
    {
        if (Exposed.Any(k => ops[k] != Defaults(k))) return true;
        await using var cmd = ds.CreateCommand("select value::text from setting where key = $1 and scope = 'global'");
        cmd.Parameters.Add(new NpgsqlParameter { Value = ExpertKey });
        return await cmd.ExecuteScalarAsync(ct) as string == "true";
    }

    /// <summary>Переключить уровень. Возврат к простым настройкам ставит стандартные значения всех операций.</summary>
    public static async Task SetExpertAsync(NpgsqlDataSource ds, bool on, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        await using var tx = await c.BeginTransactionAsync(ct);
        if (!on)
            foreach (var kind in Exposed)
            foreach (var key in Keys(kind))
            {
                await using var back = new NpgsqlCommand("update setting set value = to_jsonb($3::text) where key = $1 and scope = $2 and value <> to_jsonb($3::text)", c, tx);
                foreach (var v in new[] { key, Scope(kind), Defaults(kind).Get(key) }) back.Parameters.Add(new NpgsqlParameter { Value = v });
                await back.ExecuteNonQueryAsync(ct);
            }
        await using var cmd = new NpgsqlCommand("""
            with s as (insert into setting (key, scope, value) values ($1, 'global', to_jsonb($2::boolean))
                       on conflict (key, scope) do update set value = excluded.value where setting.value <> excluded.value returning 1)
            insert into audit_log (actor, action, details) select 'panel', 'setting.expert', jsonb_build_object('value', $2::boolean) from s
            """, c, tx);
        cmd.Parameters.Add(new NpgsqlParameter { Value = ExpertKey });
        cmd.Parameters.Add(new NpgsqlParameter { Value = on });
        await cmd.ExecuteNonQueryAsync(ct);
        await tx.CommitAsync(ct);
    }
}
