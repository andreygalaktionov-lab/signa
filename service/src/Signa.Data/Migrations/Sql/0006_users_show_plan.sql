-- Этап 4: пользователи в панели и «показывать план» по заданию.

-- Бейдж (код на карточке кладовщика) хранится как SHA-256 hex: код напечатан на карточке и секретом не является, а ТСД
-- ищет пользователя по бейджу одним обращением к индексу. Один бейдж — один действующий пользователь.
create unique index app_user_badge_uq on app_user (badge_hash) where badge_hash is not null and not deleted and active;

-- Когда пользователя завели и меняли в панели (для списка; синхронизация идёт по rev).
alter table app_user
    add column created_at timestamptz not null default now(),
    add column updated_at timestamptz not null default now();

-- «Показывать план на ТСД» — task.settings.show_plan (true/false). Ключа нет — действует настройка панели
-- tsd.show_plan_default (строка в setting появляется только после изменения; по умолчанию false — слепой пересчёт).
