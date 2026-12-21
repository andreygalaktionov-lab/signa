-- Этап 3: API ТСД (contracts/tsd-api-v1.md, ADR-0005, ADR-0007). Подключение и подпись устройств, приём сканов
-- (отклонённые события хранятся), отмена скана, документы «Сбор ШК», часовой пояс склада, журнал устройства.

-- ---------------------------------------------------------------- Устройство
-- seq_window — битовая маска уже принятых seq ниже last_seq (бит k = seq last_seq - k): параллельные запросы одного ТСД
-- (сканы и heartbeat) могут прийти не по порядку, повтор при этом всё равно отклоняется.
alter table device
    add column seq_window    bigint not null default 0,
    add column disabled_at   timestamptz,
    add column last_ip       text,
    add column battery       smallint,
    add column unsent        int,
    add column clock_skew_ms bigint,      -- время службы минус время ТСД в момент heartbeat
    add column device_tz     text,        -- часовой пояс ТСД, как он его сообщил («Europe/Moscow +03:00»)
    add column last_error    text,
    add column last_error_at timestamptz;

-- Повтор pair с тем же кодом и тем же ключом (ответ потерялся) возвращает то же устройство.
alter table pairing_code add column device_id bigint references device (id);

-- Журнал «что присылает ТСД» (POST /api/v1/device/diagnostics); хранится последние 500 записей на устройство.
create table device_log (
    id          bigint generated always as identity primary key,
    device_id   bigint not null references device (id),
    at          timestamptz not null default now(),
    device_time timestamptz,
    kind        text not null,
    payload     jsonb not null
);
create index device_log_device_ix on device_log (device_id, id);

-- ---------------------------------------------------------------- Задания
-- «Сбор ШК» — документ, который создаёт ТСД (docs/spec/lite-scope.md): задание вида collect с источником tsd.
alter table task drop constraint task_kind_check;
alter table task add constraint task_kind_check check (kind in ('shipment', 'receipt', 'inventory', 'collect'));
-- Завершение идемпотентно по uuid запроса finish.
alter table task
    add column finish_uuid        uuid unique,
    add column finished_device_id bigint references device (id);

-- В лайт-версии пользователей может ещё не быть: задание берёт устройство.
alter table task_executor alter column user_id drop not null;
create unique index task_executor_active_uq on task_executor (task_id, device_id) where released_at is null;

-- Одна строка на товар и упаковку в задании: товар не из задания, отсканированный с двух ТСД, даёт одну строку.
create unique index task_line_item_uq on task_line (task_id, item_id, variant_id, package_id) nulls not distinct;
-- Подтверждённое расхождение (finish.confirmed_discrepancies).
alter table task_line
    add column confirmed_at      timestamptz,
    add column confirmed_user_id bigint references app_user (id);

-- ---------------------------------------------------------------- Сканы
-- reject — событие сохранено, но не принято: { code, message_key, args }. Повтор пачки даёт тот же ответ, а скан не
-- теряется (видно, что и почему отклонено). device_tz_offset — смещение часов ТСД в минутах, как оно пришло в «t»
-- (device_time хранится как момент UTC).
alter table scan_event
    add column reject           jsonb,
    add column device_tz_offset smallint;
drop index scan_event_marking_uq;
create unique index scan_event_marking_uq on scan_event (task_id, marking_code)
    where marking_code is not null and kind = 'scan' and not undone and reject is null;
-- Пересчёт факта по строке.
create index scan_event_line_ix on scan_event (line_id, id) where line_id is not null;

-- Часовой пояс склада (warehouse.timezone) — строка в setting появляется, только когда его меняют в панели; без неё —
-- Asia/Tashkent (Signa.Data.WarehouseTime.DefaultZone, контракт ТСД — так же).
