-- Этап 2 (ADR-0004, docs/spec/lite-scope.md, contracts/excel-v1.md): штрихкоды без товара, идемпотентная загрузка Excel,
-- повторный скан кода маркировки после отмены, кто привязал штрихкод, отметка о выгрузке.

-- ---------------------------------------------------------------- Штрихкоды без товара
-- Код прошёл фильтр, но товара в справочнике нет. Хранится по заданию (task_id) или по сбору ШК вне задания (task_id пусто);
-- повторный скан того же кода увеличивает счётчик. В Excel выгружается как есть.
create table unknown_barcode (
    id              bigint generated always as identity primary key,
    task_id         bigint references task (id) on delete cascade,
    value           text not null,
    code_type       text,
    scan_count      int not null default 1 check (scan_count > 0),
    first_user_id   bigint references app_user (id),
    first_device_id bigint references device (id),
    first_at        timestamptz not null default now(),
    last_at         timestamptz not null default now(),
    item_id         bigint references item (id),  -- товар, к которому код привязали позже (сбор ШК)
    rev             bigint not null,
    rev_xid         xid8 not null,
    unique nulls not distinct (task_id, value)
);
create index unknown_barcode_rev_xid_ix on unknown_barcode (rev_xid, rev);
create trigger unknown_barcode_rev_ins before insert on unknown_barcode for each row execute function signa_bump_rev();
create trigger unknown_barcode_rev_upd before update on unknown_barcode for each row
    when (old.* is distinct from new.*) execute function signa_bump_rev();

-- ---------------------------------------------------------------- Кто и когда привязал штрихкод (Штрихкоды.xlsx, §4)
alter table barcode
    add column bound_user_id   bigint references app_user (id),
    add column bound_device_id bigint references device (id),
    add column bound_at        timestamptz not null default now();
create index barcode_tsd_ix on barcode (bound_at) where source = 'tsd';

-- ---------------------------------------------------------------- Идемпотентная загрузка файла
-- Тот же файл (SHA-256 содержимого) второй раз ничего не меняет: вставка в inbox_batch — в транзакции загрузки.
alter table inbox_batch
    add column file_sha256 bytea check (file_sha256 is null or length(file_sha256) = 32),
    add column file_name   text,
    add column summary     jsonb;
alter table inbox_batch drop constraint inbox_batch_check;
alter table inbox_batch add constraint inbox_batch_key_check
    check (uuid is not null or file_sha256 is not null or (exchange_node is not null and batch_no is not null));
create unique index inbox_batch_file_uq on inbox_batch (kind, file_sha256) where file_sha256 is not null;
create index inbox_batch_received_ix on inbox_batch (received_at);

-- ---------------------------------------------------------------- Задание из Excel: одно на «операция + номер»
create unique index task_excel_uq on task (kind, number) where source = 'excel';

-- ---------------------------------------------------------------- Отмена скана и код маркировки
-- undo несёт uuid отменённого скана (undo_of); сам скан помечается undone. Уникальность кода маркировки в задании —
-- только среди неотменённых сканов: после отмены ту же пачку можно отсканировать снова.
alter table scan_event
    add column undo_of uuid,
    add column undone  boolean not null default false;
drop index scan_event_marking_uq;
create unique index scan_event_marking_uq on scan_event (task_id, marking_code)
    where marking_code is not null and kind = 'scan' and not undone;

-- ---------------------------------------------------------------- Отметка «выгружено» (не меняет задание и его rev)
create table export_log (
    id      bigint generated always as identity primary key,
    kind    text not null check (kind in ('task_result', 'barcodes')),
    task_id bigint references task (id) on delete cascade,
    at      timestamptz not null default now(),
    rows    int not null default 0
);
create index export_log_task_ix on export_log (task_id, at);
