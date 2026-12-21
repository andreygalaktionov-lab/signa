-- ADR-0006: курсор синхронизации, безопасный при параллельных транзакциях.
-- У каждой строки с rev появляется rev_xid — номер транзакции (xid8, 64 бита, не переполняется), которая её изменила.
-- Читатель отдаёт только строки транзакций старше самой старой незавершённой (pg_snapshot_xmin), упорядочив по (rev_xid, rev):
-- всё, что закоммитится позже, получит rev_xid не меньше этой границы и попадёт в следующую порцию. Писатели не блокируются.

create or replace function signa_bump_rev() returns trigger language plpgsql as $$
begin
    -- pg_current_xact_id() сначала: присваивает транзакции номер раньше, чем она возьмёт rev.
    new.rev_xid := pg_current_xact_id();
    new.rev := nextval('rev_seq');
    return new;
end
$$;

do $$
declare t text;
begin
    foreach t in array array['warehouse', 'item', 'item_variant', 'package', 'barcode', 'series',
                             'app_user', 'task', 'setting', 'scanner_preset']
    loop
        -- Уже существующие строки получают номер транзакции миграции: после её коммита они видны читателю.
        execute format('alter table %I add column rev_xid xid8 not null default pg_current_xact_id()', t);
        execute format('alter table %I alter column rev_xid drop default', t);
        execute format('drop index %I', t || '_rev_ix');
        execute format('create index %1$s_rev_xid_ix on %1$I (rev_xid, rev)', t);
    end loop;
end
$$;
