using Npgsql;

namespace Signa.Service.Api;

/// <summary>Расхождение по товару в базовых единицах (строки товара по упаковкам сложены с коэффициентом).</summary>
/// <param name="Kind">shortage — меньше плана, surplus — больше плана, foreign — товар не из задания (строки добавлены сканом).</param>
/// <param name="Lines">id строк задания этого товара — их ТСД присылает в finish.confirmed_discrepancies.</param>
public sealed record DiscrepancyOut(long Item, string Kind, decimal? Plan, decimal Fact, List<long> Lines);

public sealed record DiscrepancySummary(
    Guid Uuid, string Status, int Version, string Shortage, string Foreign, string? Blocked, int Total, int Matched,
    List<DiscrepancyOut> Lines);
// Total — товаров из документа; Matched — из них без расхождения; Blocked — message_key, если завершение запрещено.

/// <summary>
/// Сводка расхождений задания (GET /api/v1/tasks/{uuid}/discrepancies и проверка finish). План отдаётся всегда, даже при
/// show_plan = false: ТСД запрашивает сводку только после того, как кладовщик сказал «Завершить» — слепой пересчёт к
/// этому моменту окончен (docs/reports/stage-4b.md).
/// </summary>
public static class Discrepancies
{
    private sealed record Row(long Line, long Item, decimal? Plan, decimal Fact, bool Added, decimal Factor);

    /// <summary>
    /// Сводка для ТСД. Запрос пишется в audit_log (task.summary: ТСД и пользователь) — в истории задания видно, когда
    /// кладовщику был показан план слепого пересчёта.
    /// </summary>
    public static async Task<DiscrepancySummary> GetAsync(NpgsqlDataSource ds, DeviceContext dev, Guid uuid, Guid? user, CancellationToken ct)
    {
        await using var c = await ds.OpenConnectionAsync(ct);
        long id;
        string status, kind;
        int version;
        await using (var q = new NpgsqlCommand("select id, status, kind, version from task where uuid = $1", c))
        {
            q.Parameters.Add(new NpgsqlParameter { Value = uuid });
            await using var r = await q.ExecuteReaderAsync(ct);
            if (!await r.ReadAsync(ct)) throw ApiException.NotFound("task");
            (id, status, kind, version) = (r.GetInt64(0), r.GetString(1), r.GetString(2), r.GetInt32(3));
        }
        await using (var a = new NpgsqlCommand("""
            insert into audit_log (user_id, actor, action, details)
            values ((select id from app_user where uuid = $3), 'device', 'task.summary', jsonb_build_object('task', $1::bigint, 'device', $2::bigint))
            """, c))
        {
            a.Parameters.Add(new NpgsqlParameter { Value = id });
            a.Parameters.Add(new NpgsqlParameter { Value = dev.Id });
            a.Parameters.Add(new NpgsqlParameter { Value = (object?)user ?? DBNull.Value, NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid });
            await a.ExecuteNonQueryAsync(ct);
        }
        var settings = await OpSettings.LoadAsync(c, null, kind, ct);
        var (lines, total) = await LoadAsync(c, null, id, ct);
        return new DiscrepancySummary(uuid, status, version, settings.Shortage, settings.Foreign, Blocked(settings, lines), total,
            total - lines.Count(l => l.Kind != "foreign"), lines);
    }

    /// <summary>Причина, по которой завершение запрещено настройками (message_key для ТСД), или null.</summary>
    public static string? Blocked(OpSettings s, List<DiscrepancyOut> lines) =>
        s.Shortage == "forbid" && lines.Any(l => l.Kind == "shortage") ? ShortageBlocked
        // План мог уменьшиться в 1С уже после отбора: лишнее сначала убирают.
        : s.Over == "forbid" && lines.Any(l => l.Kind == "surplus" || l.Kind == "foreign" && s.Foreign == "forbid") ? OverBlocked : null;

    public const string ShortageBlocked = "err.shortage_forbidden";
    public const string OverBlocked = "err.over_finish";

    /// <summary>Расхождения по товарам и число товаров из документа (без добавленных сканом).</summary>
    public static async Task<(List<DiscrepancyOut> Lines, int Total)> LoadAsync(NpgsqlConnection c, NpgsqlTransaction? tx, long taskId, CancellationToken ct)
    {
        var rows = new List<Row>();
        await using (var q = new NpgsqlCommand("""
            select l.id, l.item_id, case when l.removed then null else l.plan end, l.fact,
                   l.removed or (l.ext_line_id is null and l.plan is null), coalesce(p.factor, 1)
            from task_line l left join package p on p.id = l.package_id
            where l.task_id = $1 and (not l.removed or l.fact <> 0) -- убрали из документа, а уже отсканировано: «не из задания»
            order by l.line_no
            """, c, tx))
        {
            q.Parameters.Add(new NpgsqlParameter { Value = taskId });
            await using var r = await q.ExecuteReaderAsync(ct);
            while (await r.ReadAsync(ct))
                rows.Add(new Row(r.GetInt64(0), r.GetInt64(1), r.IsDBNull(2) ? null : r.GetDecimal(2), r.GetDecimal(3), r.GetBoolean(4), r.GetDecimal(5)));
        }
        return Classify(rows.Select(x => (x.Line, x.Item, x.Plan, x.Fact, x.Added, x.Factor)));
    }

    /// <summary>
    /// По товару: все строки добавлены сканом и факт &gt; 0 — «не из задания»; иначе план (сумма строк с планом) против
    /// факта. Строки без плана из документа (учётного количества нет) расхождением не считаются.
    /// </summary>
    internal static (List<DiscrepancyOut> Lines, int Total) Classify(IEnumerable<(long Line, long Item, decimal? Plan, decimal Fact, bool Added, decimal Factor)> rows)
    {
        var byItem = rows.GroupBy(r => r.Item).ToList();
        var outList = new List<DiscrepancyOut>();
        var total = 0;
        foreach (var g in byItem)
        {
            var fact = g.Sum(r => r.Fact * r.Factor);
            var withPlan = g.Where(r => r.Plan != null).ToList();
            decimal? plan = withPlan.Count == 0 ? null : withPlan.Sum(r => r.Plan!.Value * r.Factor);
            var ids = g.Select(r => r.Line).ToList();
            if (g.All(r => r.Added))
            {
                if (fact == 0) continue;
                outList.Add(new DiscrepancyOut(g.Key, "foreign", null, fact, ids));
                continue;
            }
            total++;
            if (plan is not { } p) continue;
            if (fact < p) outList.Add(new DiscrepancyOut(g.Key, "shortage", p, fact, ids));
            else if (fact > p) outList.Add(new DiscrepancyOut(g.Key, "surplus", p, fact, ids));
        }
        return (outList, total);
    }
}
