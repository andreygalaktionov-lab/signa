-- Схема данных службы v1 (docs/spec/data-model.md).
-- Ключи bigint identity; внешние данные идемпотентны по uuid; курсор синхронизации — rev из rev_seq.
-- Перечисления — text + check: добавить значение проще, чем менять enum.

create extension if not exists pg_trgm;

-- Монотонный счётчик изменений на всю базу: по нему ТСД тянет дельту (GET /api/v1/sync?since=<rev>).
create sequence rev_seq as bigint;

-- rev выставляется при вставке и при каждом реальном изменении строки (повторная загрузка тех же данных rev не двигает).
create function signa_bump_rev() returns trigger language plpgsql as $$
begin
    new.rev := nextval('rev_seq');
    return new;
end
$$;

-- ---------------------------------------------------------------- 1. Справочники
create table warehouse (
    id           bigint generated always as identity primary key,
    ext_id       text,
    source       text not null default 'excel' check (source in ('excel', '1c')),
    name         text not null,
    uses_tsd     boolean not null default false,
    order_scheme boolean not null default false,
    rev          bigint not null,
    deleted      boolean not null default false
);
create unique index warehouse_ext_uq on warehouse (source, ext_id) where ext_id is not null;

create table item (
    id           bigint generated always as identity primary key,
    ext_id       text,
    source       text not null default 'excel' check (source in ('excel', '1c')),
    code         text not null,
    article      text,
    name         text not null,
    unit_name    text,
    uses_series  boolean not null default false,
    uses_marking boolean not null default false,
    search_text  text not null default '',
    rev          bigint not null,
    deleted      boolean not null default false
);
create unique index item_ext_uq on item (source, ext_id) where ext_id is not null;
create index item_code_ix on item (code);
create index item_search_trgm_ix on item using gin (search_text gin_trgm_ops);

create table item_variant (
    id      bigint generated always as identity primary key,
    ext_id  text,
    source  text not null default 'excel' check (source in ('excel', '1c')),
    item_id bigint not null references item (id),
    name    text not null,
    rev     bigint not null,
    deleted boolean not null default false
);
create unique index item_variant_ext_uq on item_variant (source, ext_id) where ext_id is not null;
create index item_variant_item_ix on item_variant (item_id);

create table package (
    id      bigint generated always as identity primary key,
    ext_id  text,
    source  text not null default 'excel' check (source in ('excel', '1c')),
    item_id bigint not null references item (id),
    name    text not null,
    factor  numeric(15, 3) not null default 1 check (factor > 0),
    rev     bigint not null,
    deleted boolean not null default false
);
create unique index package_ext_uq on package (source, ext_id) where ext_id is not null;
create index package_item_ix on package (item_id);

create table barcode (
    id         bigint generated always as identity primary key,
    uuid       uuid unique,  -- привязка с ТСД (сбор ШК) идемпотентна по uuid; у загруженных из 1С/Excel пусто
    value      text not null,
    item_id    bigint not null references item (id),
    variant_id bigint references item_variant (id),
    package_id bigint references package (id),
    source     text not null check (source in ('1c', 'excel', 'tsd')),
    rev        bigint not null,
    deleted    boolean not null default false
);
-- У одного штрихкода один товар: поиск скана — одно обращение по индексу.
create unique index barcode_value_uq on barcode (value);
create index barcode_item_ix on barcode (item_id);

create table series (
    id      bigint generated always as identity primary key,
    ext_id  text,
    source  text not null default 'excel' check (source in ('excel', '1c')),
    item_id bigint not null references item (id),
    number  text not null,
    expires date,
    rev     bigint not null,
    deleted boolean not null default false
);
create unique index series_ext_uq on series (source, ext_id) where ext_id is not null;
create index series_item_ix on series (item_id);

-- ---------------------------------------------------------------- 2. Пользователи, устройства, лицензия
create table app_user (
    id         bigint generated always as identity primary key,
    uuid       uuid not null unique default gen_random_uuid(),
    name       text not null,
    role       text not null check (role in ('picker', 'senior', 'admin')),
    pin_hash   text,
    badge_hash text,
    lang       text not null default 'ru' check (lang in ('ru', 'uz', 'en')),
    ext_id     text,
    active     boolean not null default true,
    rev        bigint not null,
    deleted    boolean not null default false
);
create unique index app_user_ext_uq on app_user (ext_id) where ext_id is not null;

create table device (
    id             bigint generated always as identity primary key,
    uuid           uuid not null unique default gen_random_uuid(),
    name           text not null,
    public_key     bytea not null,
    model          text,
    android        text,
    app_version    text,
    scanner_preset text,
    last_seen      timestamptz,
    last_seq       bigint not null default 0,
    state          text not null default 'active' check (state in ('active', 'disabled', 'replaced')),
    replaced_by    bigint references device (id),
    created_at     timestamptz not null default now()
);

create table pairing_code (
    id         bigint generated always as identity primary key,
    code_hash  text not null unique,
    expires_at timestamptz not null,
    used_at    timestamptz,
    created_at timestamptz not null default now()
);

create table license (
    id              bigint generated always as identity primary key,
    payload         jsonb not null,
    signature       text not null,
    installation_id uuid not null,
    loaded_at       timestamptz not null default now()
);

-- ---------------------------------------------------------------- 3. Задания
create table task (
    id             bigint generated always as identity primary key,
    uuid           uuid not null unique default gen_random_uuid(),
    kind           text not null check (kind in ('shipment', 'receipt', 'inventory')),
    source         text not null check (source in ('1c', 'excel', 'tsd')),
    warehouse_id   bigint references warehouse (id),
    number         text not null,
    doc_date       date,
    counterparty   text,
    status         text not null default 'new'
                   check (status in ('new', 'in_progress', 'paused', 'finished', 'sending', 'done', 'error', 'cancelled')),
    version        int not null default 1,
    multi_executor boolean not null default false,
    settings       jsonb not null default '{}',
    rev            bigint not null,
    created_at     timestamptz not null default now(),
    finished_at    timestamptz
);
create index task_status_ix on task (status);

create table task_source (
    id       bigint generated always as identity primary key,
    task_id  bigint not null references task (id) on delete cascade,
    ext_id   text,
    number   text not null,
    doc_date date
);
create index task_source_task_ix on task_source (task_id);

create table task_line (
    id          bigint generated always as identity primary key,
    task_id     bigint not null references task (id) on delete cascade,
    line_no     int not null,
    item_id     bigint not null references item (id),
    variant_id  bigint references item_variant (id),
    package_id  bigint references package (id),
    series_id   bigint references series (id),
    plan        numeric(15, 3),  -- пусто: инвентаризация без учётного количества / товар не из задания
    fact        numeric(15, 3) not null default 0,
    ext_line_id text,
    removed     boolean not null default false,
    unique (task_id, line_no)
);

create table task_executor (
    id          bigint generated always as identity primary key,
    task_id     bigint not null references task (id) on delete cascade,
    user_id     bigint not null references app_user (id),
    device_id   bigint not null references device (id),
    taken_at    timestamptz not null default now(),
    released_at timestamptz
);
create index task_executor_active_ix on task_executor (task_id) where released_at is null;

-- ---------------------------------------------------------------- 4. Сканы
create table scan_event (
    id           bigint generated always as identity primary key,
    uuid         uuid not null unique,
    device_id    bigint not null references device (id),
    device_seq   bigint not null,
    task_id      bigint references task (id),  -- пусто: сбор ШК вне задания
    line_id      bigint references task_line (id),
    user_id      bigint references app_user (id),
    raw          text not null,
    code_type    text,
    item_id      bigint references item (id),
    variant_id   bigint references item_variant (id),
    package_id   bigint references package (id),
    qty          numeric(15, 3) not null default 1,
    marking_code text,
    serial       text,
    kind         text not null check (kind in ('scan', 'set_qty', 'reset_line', 'undo')),
    device_time  timestamptz,
    received_at  timestamptz not null default now(),
    unique (device_id, device_seq)
);
create index scan_event_task_line_ix on scan_event (task_id, line_id);
create index scan_event_received_ix on scan_event (received_at);
-- Повторный скан той же упаковки с маркировкой не даёт +1 даже с двух ТСД.
create unique index scan_event_marking_uq on scan_event (task_id, marking_code)
    where marking_code is not null and kind = 'scan';

-- ---------------------------------------------------------------- 5. Очереди
create table outbox (
    id         bigint generated always as identity primary key,
    uuid       uuid not null unique default gen_random_uuid(),
    task_id    bigint references task (id),
    target     text not null check (target in ('1c', 'excel')),
    payload    jsonb not null,
    state      text not null default 'pending' check (state in ('pending', 'taken', 'done', 'error')),
    attempts   int not null default 0,
    error_text text,
    created_at timestamptz not null default now(),
    done_at    timestamptz,
    result     jsonb
);
-- Обработчик берёт работу select … for update skip locked: индекс только по незавершённым.
create index outbox_work_ix on outbox (id) where state in ('pending', 'taken');

create table inbox_batch (
    id            bigint generated always as identity primary key,
    uuid          uuid unique,
    exchange_node text,
    batch_no      bigint,
    kind          text not null,
    rows          int not null default 0,
    received_at   timestamptz not null default now(),
    applied_at    timestamptz,
    unique (exchange_node, batch_no),
    check (uuid is not null or (exchange_node is not null and batch_no is not null))
);

-- ---------------------------------------------------------------- 6. Настройки и служебное
create table setting (
    id    bigint generated always as identity primary key,
    key   text not null,
    scope text not null default 'global',  -- global / warehouse:<id> / op:<kind>
    value jsonb not null,
    rev   bigint not null,
    unique (key, scope)
);

create table scanner_preset (
    id            bigint generated always as identity primary key,
    vendor        text not null,
    model_pattern text,
    actions       jsonb not null default '[]',
    extras        jsonb not null default '[]',
    confirmed     boolean not null default false,
    rev           bigint not null,
    deleted       boolean not null default false
);

create table apk_release (
    id           bigint generated always as identity primary key,
    version_code int not null unique,
    version_name text not null,
    file_path    text not null,
    sha256       text not null,
    is_current   boolean not null default false,
    uploaded_at  timestamptz not null default now()
);
create unique index apk_release_current_uq on apk_release (is_current) where is_current;

create table audit_log (
    id      bigint generated always as identity primary key,
    at      timestamptz not null default now(),
    user_id bigint references app_user (id),
    actor   text not null,
    action  text not null,
    details jsonb
);
create index audit_log_at_ix on audit_log (at);

-- ---------------------------------------------------------------- rev: триггеры и индексы для дельты
do $$
declare t text;
begin
    foreach t in array array['warehouse', 'item', 'item_variant', 'package', 'barcode', 'series',
                             'app_user', 'task', 'setting', 'scanner_preset']
    loop
        execute format('create trigger %1$s_rev_ins before insert on %1$I for each row execute function signa_bump_rev()', t);
        execute format('create trigger %1$s_rev_upd before update on %1$I for each row '
                       'when (old.* is distinct from new.*) execute function signa_bump_rev()', t);
        execute format('create index %1$s_rev_ix on %1$I (rev)', t);
    end loop;
end
$$;
