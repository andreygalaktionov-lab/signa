-- ADR-0012: обмен с 1С (contracts/onec-api-v1.md).

-- Ключ подключения 1С (хеш) и сведения о последнем обмене. Не в setting: та таблица уходит на ТСД.
create table onec_link (
    id         bigint generated always as identity primary key,
    key_hash   text not null unique,
    created_at timestamptz not null default now(),
    revoked_at timestamptz,
    last_seen  timestamptz,
    info       jsonb
);
-- Действующий ключ один.
create unique index onec_link_active_uq on onec_link ((true)) where revoked_at is null;

-- Мерный товар (вес, длина, объём) — признак единицы 1С. Пусто — неизвестно (Excel): ТСД судит по названию единицы.
alter table item add column measured boolean;

-- Документ 1С → задание: одно на ссылку.
alter table task add column ext_id text;
create unique index task_ext_uq on task (source, ext_id) where ext_id is not null;

create index outbox_onec_ix on outbox (id) where target = '1c' and state = 'pending';
