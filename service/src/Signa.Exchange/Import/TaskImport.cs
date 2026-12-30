using Npgsql;
using NpgsqlTypes;
using Signa.Exchange.Codes;
using Signa.Exchange.Excel;
using static Signa.Exchange.Import.ItemImport;

namespace Signa.Exchange.Import;

/// <summary>
/// Задания.xlsx (contracts/excel-v1.md §2): строки с одинаковыми «Операция + Номер» — одно задание.
/// Повторная загрузка: «Новое» — заменяется, «В работе»/«Приостановлено» — план обновляется, отсканированное остаётся,
/// версия растёт (ТСД покажет «Задание изменено»); «Завершено» и дальше — ошибка строки.
/// </summary>
internal static class TaskImport
{
    private const int MaxText = 500;

    public static async Task RunAsync(NpgsqlConnection c, TableReader reader, ImportReport report, ImportOptions options, CancellationToken ct)
    {
        var layout = FileLayout.Tasks;
        string Col(string key) => layout.Column(key).TextKey;
        var started = System.Diagnostics.Stopwatch.GetTimestamp();

        await Exec(c, """
            create temp table stg_task (row_no int not null, kind text not null, number text not null, doc_date date,
                warehouse text, counterparty text, code text, barcode text, name text, package text, plan numeric(15,3),
                show_plan boolean, item_id bigint, package_id bigint) on commit drop;
            create temp table chg (task_id bigint primary key, is_new boolean not null) on commit drop;
            """, ct);

        await using (var w = await c.BeginBinaryImportAsync(
            "copy stg_task (row_no, kind, number, doc_date, warehouse, counterparty, code, barcode, name, package, plan, show_plan) from stdin (format binary)", ct))
        {
            w.Timeout = TimeSpan.FromSeconds(ImportSql.TimeoutSeconds);
            foreach (var r in reader.Rows(layout))
            {
                report.Rows++;
                var kindText = r["kind"];
                var kind = CellParse.Kind(kindText);
                if (kindText == null) { report.Error(r.Number, "err.required", new LocalizedArg(Col("kind"))); continue; }
                if (kind == null) { report.Error(r.Number, "err.kind", kindText); continue; }
                // Лайт-версия: отгрузка и приёмка приходят вместе с 1С (ADR-0004).
                if (kind != "inventory") { report.Error(r.Number, "err.kind_lite", new LocalizedArg("kind." + kind)); continue; }

                var number = r["number"];
                if (number == null) { report.Error(r.Number, "err.required", new LocalizedArg(Col("number"))); continue; }
                if (number.Length > 100) { report.Error(r.Number, "err.too_long", new LocalizedArg(Col("number")), 100); continue; }

                DateOnly? date = null;
                if (r["date"] is { } dateText)
                {
                    if (!CellParse.TryDate(dateText, out var d)) { report.Error(r.Number, "err.date", new LocalizedArg(Col("date")), dateText); continue; }
                    date = d;
                }

                var code = r["code"];
                var raw = r["barcode"];
                if (code == null && raw == null) { report.Error(r.Number, "err.code_or_barcode"); continue; }
                string? barcode = null;
                if (raw != null)
                {
                    var check = BarcodeValidator.Check(raw);
                    if (!check.Ok) { report.Error(r.Number, "err.barcode", raw, new LocalizedArg(check.Reason!)); continue; }
                    if (check.Warning != null) report.Warnings++;
                    barcode = check.Value;
                }

                decimal? plan = null;
                if (r["plan"] is { } planText)
                {
                    if (!CellParse.TryDecimal(planText, out var p) || p < 0)
                    {
                        report.Error(r.Number, "err.not_negative", new LocalizedArg(Col("plan")), planText);
                        continue;
                    }
                    plan = p;
                }
                if (!CellParse.TryYesNo(r["show_plan"], out var showPlan))
                {
                    report.Error(r.Number, "err.yes_no", new LocalizedArg(Col("show_plan")), r["show_plan"]);
                    continue;
                }
                var package = Cut(r["package"]);
                if (CellParse.IsBaseUnit(package)) package = null;

                await w.StartRowAsync(ct);
                await w.WriteAsync(r.Number, NpgsqlDbType.Integer, ct);
                await w.WriteAsync(kind, NpgsqlDbType.Text, ct);
                await w.WriteAsync(number, NpgsqlDbType.Text, ct);
                if (date is { } dd) await w.WriteAsync(dd, NpgsqlDbType.Date, ct); else await w.WriteNullAsync(ct);
                await WriteNullable(w, Cut(r["warehouse"]), ct);
                await WriteNullable(w, Cut(r["counterparty"]), ct);
                await WriteNullable(w, code is { Length: > 100 } ? code[..100] : code, ct);
                await WriteNullable(w, barcode, ct);
                await WriteNullable(w, Cut(r["name"]), ct);
                await WriteNullable(w, package, ct);
                if (plan is { } pp) await w.WriteAsync(pp, NpgsqlDbType.Numeric, ct); else await w.WriteNullAsync(ct);
                if (showPlan is { } sp) await w.WriteAsync(sp, NpgsqlDbType.Boolean, ct); else await w.WriteNullAsync(ct);
            }
            await w.CompleteAsync(ct);
        }
        report.ReadMs = System.Diagnostics.Stopwatch.GetElapsedTime(started).TotalMilliseconds;
        started = System.Diagnostics.Stopwatch.GetTimestamp();

        await Exec(c, "analyze stg_task", ct);

        // Товар: по коду (сначала из Excel), затем по штрихкоду; упаковка — из штрихкода, если колонка пустая.
        await Exec(c, """
            update stg_task s set item_id = (
                select i.id from item i where i.code = s.code and not i.deleted order by (i.source = 'excel') desc, i.id limit 1)
            where s.code is not null
            """, ct);
        // Код подходит нескольким товарам, а колонки «Код» нет — какой нужен, неизвестно.
        await ReadErrors(c, """
            delete from stg_task s where s.item_id is null and s.barcode is not null
              and (select count(*) from barcode b where b.value = s.barcode and not b.deleted) > 1
            returning s.row_no, s.barcode
            """, report, rd => ("err.barcode_ambiguous", [rd.GetString(1)]), ct);
        await Exec(c, """
            update stg_task s set item_id = b.item_id, package_id = case when s.package is null then b.package_id end
            from barcode b
            where s.barcode is not null and b.value = s.barcode and not b.deleted and b.item_id = coalesce(s.item_id, b.item_id)
            """, ct);

        // Товара нет в справочнике, но есть наименование — создаётся (contracts/excel-v1.md §2, колонка «Наименование»).
        report.Count("items_created", await Exec(c, """
            insert into item (source, ext_id, code, name, search_text)
            select distinct on (coalesce(s.code, s.barcode)) 'excel', coalesce(s.code, s.barcode), coalesce(s.code, s.barcode), s.name,
                   lower(regexp_replace(concat_ws('|', coalesce(s.code, s.barcode), s.name), '\s+', '', 'g'))
            from stg_task s where s.item_id is null and s.name is not null
            order by coalesce(s.code, s.barcode), s.row_no
            on conflict (source, ext_id) where ext_id is not null do update set deleted = false, name = excluded.name where item.deleted
            """, ct));
        await Exec(c, """
            insert into barcode (value, item_id, source)
            select distinct on (s.barcode) s.barcode, i.id, 'excel'
            from stg_task s join item i on i.source = 'excel' and i.ext_id = coalesce(s.code, s.barcode)
            where s.item_id is null and s.name is not null and s.barcode is not null
              and not exists (select 1 from barcode o where o.value = s.barcode and not o.deleted)
            order by s.barcode, s.row_no
            on conflict (value, item_id) do update set deleted = false, package_id = null, source = 'excel'
            """, ct);
        await Exec(c, """
            update stg_task s set item_id = i.id from item i
            where s.item_id is null and s.name is not null and i.source = 'excel' and i.ext_id = coalesce(s.code, s.barcode)
            """, ct);
        await ReadErrors(c, "delete from stg_task where item_id is null returning row_no", report, rd => ("err.item_not_found", []), ct);

        await Exec(c, """
            update stg_task s set package_id = p.id from package p
            where s.package is not null and p.item_id = s.item_id and not p.deleted and lower(p.name) = lower(s.package)
            """, ct);
        await ReadErrors(c, """
            delete from stg_task s where s.package is not null and s.package_id is null
            returning s.row_no, coalesce(s.code, s.barcode), s.package
            """, report, rd => ("err.package_not_found", [rd.GetString(1), rd.GetString(2)]), ct);

        // Задания из файла блокируются до конца транзакции: ТСД не завершит задание посреди обновления плана.
        await Exec(c, """
            select t.id from task t
            where t.source = 'excel' and (t.kind, t.number) in (select distinct kind, number from stg_task)
            order by t.id for update
            """, ct);
        await ReadErrors(c, """
            delete from stg_task s using task t
            where t.source = 'excel' and t.kind = s.kind and t.number = s.number and t.status not in ('new', 'in_progress', 'paused')
            returning s.row_no, s.number, t.status
            """, report, rd => ("err.task_done", [rd.GetString(1), new LocalizedArg("status." + rd.GetString(2))]), ct);

        await using (var cmd = ImportSql.Command("""
            insert into warehouse (source, ext_id, name, uses_tsd)
            select distinct on (coalesce(lower(s.warehouse), '')) 'excel', coalesce(lower(s.warehouse), ''), coalesce(s.warehouse, $1), true
            from stg_task s
            order by coalesce(lower(s.warehouse), ''), s.row_no
            on conflict (source, ext_id) where ext_id is not null do update set deleted = false where warehouse.deleted
            """, c))
        {
            cmd.Parameters.Add(new NpgsqlParameter { Value = ExchangeText.Get("warehouse.default", options.Lang) });
            await cmd.ExecuteNonQueryAsync(ct);
        }

        await Exec(c, """
            -- Шапка задания: первое непустое значение каждой колонки; пустое при повторной загрузке не стирает старое.
            create temp table hh on commit drop as
            select s.kind, s.number,
                   (array_agg(s.doc_date order by s.row_no) filter (where s.doc_date is not null))[1] as doc_date,
                   (array_agg(s.counterparty order by s.row_no) filter (where s.counterparty is not null))[1] as counterparty,
                   (array_agg(s.show_plan order by s.row_no) filter (where s.show_plan is not null))[1] as show_plan,
                   (select w.id from warehouse w where w.source = 'excel' and w.ext_id = lower(
                       (array_agg(s.warehouse order by s.row_no) filter (where s.warehouse is not null))[1])) as wh
            from stg_task s group by s.kind, s.number;

            with u as (
                update task t set doc_date = coalesce(h.doc_date, t.doc_date), warehouse_id = coalesce(h.wh, t.warehouse_id),
                       counterparty = coalesce(h.counterparty, t.counterparty),
                       settings = case when h.show_plan is null then t.settings else t.settings || jsonb_build_object('show_plan', h.show_plan) end
                from hh h
                where t.source = 'excel' and t.kind = h.kind and t.number = h.number
                  and (t.doc_date, t.warehouse_id, t.counterparty, (t.settings->>'show_plan')::boolean)
                      is distinct from (coalesce(h.doc_date, t.doc_date), coalesce(h.wh, t.warehouse_id), coalesce(h.counterparty, t.counterparty),
                                        coalesce(h.show_plan, (t.settings->>'show_plan')::boolean))
                returning t.id)
            insert into chg select id, false from u;

            with i as (
                insert into task (kind, source, number, doc_date, warehouse_id, counterparty, multi_executor, settings)
                select h.kind, 'excel', h.number, h.doc_date,
                       coalesce(h.wh, (select w.id from warehouse w where w.source = 'excel' and w.ext_id = '')), h.counterparty,
                       h.kind = 'inventory', case when h.show_plan is null then '{}'::jsonb else jsonb_build_object('show_plan', h.show_plan) end
                from hh h
                where not exists (select 1 from task t where t.source = 'excel' and t.kind = h.kind and t.number = h.number)
                on conflict do nothing
                returning id)
            insert into chg select id, true from i;

            insert into task_source (task_id, number, doc_date)
            select t.id, t.number, t.doc_date from task t join chg on chg.task_id = t.id and chg.is_new;

            create temp table stg_line on commit drop as
            select t.id as task_id, t.status, s.item_id, s.package_id, min(s.row_no) as first_row, sum(s.plan) as plan
            from stg_task s join task t on t.source = 'excel' and t.kind = s.kind and t.number = s.number
            group by t.id, t.status, s.item_id, s.package_id;
            analyze stg_line;
            """, ct);

        report.Count("lines_updated", await Scalar(c, """
            with u as (
                update task_line l set plan = n.plan, removed = false, ext_line_id = coalesce(l.ext_line_id, 'excel')
                from stg_line n
                where l.task_id = n.task_id and l.item_id = n.item_id and l.package_id is not distinct from n.package_id
                  and l.variant_id is null
                  and (l.plan, l.removed, l.ext_line_id is null) is distinct from (n.plan, false, false)
                returning l.task_id),
            c as (insert into chg select distinct task_id, false from u on conflict do nothing)
            select count(*)::int from u
            """, ct));
        report.Count("lines_new", await Scalar(c, """
            with mx as (
                select task_id, max(line_no) as m from task_line where task_id in (select task_id from stg_line) group by task_id),
            ins as (
                insert into task_line (task_id, line_no, item_id, package_id, plan, ext_line_id)
                select n.task_id, coalesce(mx.m, 0) + row_number() over (partition by n.task_id order by n.first_row),
                       n.item_id, n.package_id, n.plan, 'excel'
                from stg_line n left join mx on mx.task_id = n.task_id
                where not exists (select 1 from task_line l where l.task_id = n.task_id and l.item_id = n.item_id
                                  and l.package_id is not distinct from n.package_id and l.variant_id is null)
                returning task_id),
            c as (insert into chg select distinct task_id, false from ins on conflict do nothing)
            select count(*)::int from ins
            """, ct));

        // Строки документа, которых нет в новой версии: у «Нового» задания удаляются, в работе — помечаются removed
        // (становятся расхождением). Строки, добавленные с ТСД (ext_line_id пусто), не трогаются.
        const string missing = """
            l.ext_line_id is not null and not l.removed
            and l.task_id in (select task_id from stg_line)
            and not exists (select 1 from stg_line n where n.task_id = l.task_id and n.item_id = l.item_id
                            and n.package_id is not distinct from l.package_id)
            """;
        report.Count("lines_removed", await Scalar(c, $"""
            with d as (
                delete from task_line l
                where {missing}
                  and (select t.status from task t where t.id = l.task_id) = 'new'
                  and not exists (select 1 from scan_event e where e.line_id = l.id)
                returning l.task_id),
            c as (insert into chg select distinct task_id, false from d on conflict do nothing)
            select count(*)::int from d
            """, ct));
        report.Count("lines_removed", await Scalar(c, $"""
            with u as (update task_line l set removed = true where {missing} returning l.task_id),
            c as (insert into chg select distinct task_id, false from u on conflict do nothing)
            select count(*)::int from u
            """, ct));

        await using (var cmd = ImportSql.Command("""
            with v as (update task t set version = t.version + 1 from chg where chg.task_id = t.id and not chg.is_new returning 1)
            select (select count(*) from chg where is_new)::int, (select count(*) from v)::int,
                   (select count(distinct task_id) from stg_line)::int, (select count(*) from stg_line)::int
            """, c))
        await using (var rd = await cmd.ExecuteReaderAsync(ct))
        {
            await rd.ReadAsync(ct);
            report.Count("tasks_new", rd.GetInt32(0));
            report.Count("tasks_updated", rd.GetInt32(1));
            report.Count("tasks_unchanged", rd.GetInt32(2) - rd.GetInt32(0) - rd.GetInt32(1));
            report.Count("lines_total", rd.GetInt32(3));
        }
        report.ApplyMs = System.Diagnostics.Stopwatch.GetElapsedTime(started).TotalMilliseconds;
    }

    private static string? Cut(string? s) => s == null ? null : s.Length <= MaxText ? s : s[..MaxText];

    private static async Task<int> Scalar(NpgsqlConnection c, string sql, CancellationToken ct)
    {
        await using var cmd = ImportSql.Command(sql, c);
        return (int)(await cmd.ExecuteScalarAsync(ct))!;
    }

    private static async Task ReadErrors(NpgsqlConnection c, string sql, ImportReport report,
        Func<NpgsqlDataReader, (string Key, object?[] Args)> map, CancellationToken ct)
    {
        await using var cmd = ImportSql.Command(sql, c);
        await using var rd = await cmd.ExecuteReaderAsync(ct);
        var list = new List<(int, string, object?[])>();
        while (await rd.ReadAsync(ct))
        {
            var (key, args) = map(rd);
            list.Add((rd.GetInt32(0), key, args));
        }
        foreach (var (row, key, args) in list.OrderBy(x => x.Item1)) report.Error(row, key, args);
    }
}
