# Схема данных службы v1 — черновик (21.12.2026)

PostgreSQL, своя база службы. Правила: ключи `bigint generated always as identity`; всё, что приходит снаружи (ТСД, 1С, Excel), несёт `uuid` и вставляется идемпотентно (`on conflict (uuid) do nothing`); курсоры синхронизации — монотонный счётчик `rev` (одна последовательность `rev_seq` на базу), не время. Время хранится `timestamptz`, только для людей и отчётов.

Источник данных у справочников и заданий — `source`: `excel` (лайт-версия) или `1c`. Модель одна, меняется только адаптер (ADR-0004).

## 1. Справочники (копия из 1С / Excel)

Все таблицы справочников имеют общие поля: `ext_id text` (ключ во внешней системе: ссылка 1С или код из Excel), `rev bigint` (из `rev_seq` при каждом изменении — по нему ТСД тянет дельту), `deleted boolean` (надгробие вместо удаления, чтобы ТСД узнал об удалении).

| Таблица | Поля | Замечания |
|---|---|---|
| `warehouse` | id, ext_id, name, uses_tsd, order_scheme | `order_scheme` — из 1С, для Excel = false |
| `item` | id, ext_id, code, article, name, unit_name, uses_series, uses_marking, search_text | `search_text` — нормализованная строка для поиска (нижний регистр, без пробелов), индекс trigram |
| `item_variant` | id, ext_id, item_id, name | характеристика; может отсутствовать |
| `package` | id, ext_id, item_id, name, factor numeric(15,3) | «шт» = 1, «короб × 12» = 12 |
| `barcode` | id, value text, item_id, variant_id null, package_id null, source (`1c`/`excel`/`tsd`) | **уникальный индекс по `value`** (у одного штрихкода один товар — правило сбора ШК); поиск скана — одно обращение по индексу |
| `series` | id, ext_id, item_id, number, expires date null | если используются |

Весовые штрихкоды и GS1/ASL Belgisi в таблице `barcode` не хранятся: разбираются по правилам (шаблон весового, GTIN из (01) → `barcode.value` = GTIN-14 или EAN-13).

## 2. Пользователи, устройства, лицензия

| Таблица | Поля |
|---|---|
| `app_user` | id, uuid, name, role (`picker`/`senior`/`admin`), pin_hash (PBKDF2), badge_hash null, lang (`ru`/`uz`/`en`), ext_id null (сопоставление с 1С), active, rev |
| `device` | id, uuid, name, public_key (P-256, DER), model, android, app_version, scanner_preset, last_seen, last_seq bigint (защита от повтора), state (`active`/`disabled`/`replaced`), replaced_by null |
| `pairing_code` | id, code_hash, expires_at, used_at null |
| `license` | id, payload jsonb (клиент, число ТСД, выдана), signature, installation_id, loaded_at |

Где заводятся пользователи (панель или 1С) — открытый вопрос, см. `web-panel.md` §5. Схема поддерживает оба: `ext_id` заполнен — пользователь пришёл из 1С.

## 3. Задания

| Таблица | Поля | Замечания |
|---|---|---|
| `task` | id, uuid, kind (`shipment`/`receipt`/`inventory`), source (`1c`/`excel`/`tsd`), warehouse_id, number, doc_date, counterparty, status, version int, multi_executor bool, settings jsonb (снимок настроек операции на момент создания), rev, created_at, finished_at | статусы — из спецификации: `new`, `in_progress`, `paused`, `finished`, `sending`, `done`, `error`, `cancelled` |
| `task_source` | id, task_id, ext_id, number, doc_date | **несколько документов на задание сразу** (будущая волна отбора); пока всегда один |
| `task_line` | id, task_id, line_no, item_id, variant_id null, package_id null, series_id null, plan numeric(15,3), fact numeric(15,3), ext_line_id null, removed bool | `fact` — пересчитывается одним запросом из сканов; `removed` — строка удалена из документа во время работы (становится расхождением) |
| `task_executor` | task_id, user_id, device_id, taken_at, released_at null | кто в работе; занятость проверяется в одной транзакции (`select … for update`) |

Изменение документа во время работы: `task.version` растёт, строки обновляются, уже отсканированное не трогается (правила спецификации, «Жизненный цикл задания»).

## 4. Сканы — журнал событий с ТСД

```
scan_event(
  id bigint, uuid uuid unique, device_id, device_seq bigint, task_id, line_id null,
  user_id, raw text, code_type (ean13/code128/datamatrix/weight/…), item_id null, variant_id null,
  package_id null, qty numeric(15,3), marking_code text null, marking_key text null, serial text null,
  kind (scan / set_qty / reset_line / undo), device_time timestamptz (UTC), device_tz_offset smallint (мин.),
  received_at timestamptz, undo_of uuid null, undone bool, reject jsonb null (отклонённое событие: code, message_key, args)
)
unique (device_id, device_seq)
```

- Пачка до 500 событий — **одна вставка** (`insert … select from unnest(...) on conflict do nothing`), затем **один запрос** пересчёта `fact` по затронутым строкам. Число запросов не зависит от размера пачки.
- Дубль отправки (обрыв сети) отсекается по `uuid` и по `(device_id, device_seq)`.
- Код маркировки уникален в пределах задания: частичный уникальный индекс `(task_id, marking_key) where marking_key is not null and kind='scan' and not undone and reject is null` — повторный скан той же упаковки не даёт +1 даже с двух ТСД. `marking_key` = GTIN-14 + GS + серийный номер (миграция 0005): та же пачка с GS и без — один ключ (ADR-0007 §3).
- Отклонённые события тоже хранятся (`reject`), в факт и выгрузку не входят; повтор пачки даёт тот же ответ.
- История хранится N дней (настройка, по умолчанию 180), чистит фоновый обработчик пачками.

## 5. Очереди

| Таблица | Назначение |
|---|---|
| `outbox` | результаты к получателю: id, uuid, task_id, target (`1c`/`excel`), payload jsonb, state (`pending`/`taken`/`done`/`error`), attempts, error_text, created_at, done_at, result jsonb (ссылки на документы 1С) |
| `inbox_batch` | принятые порции из 1С/Excel: id, uuid или (`exchange_node`, `batch_no`), kind, rows, received_at, applied_at — идемпотентность приёма порций |

Обработчики берут работу `select … for update skip locked limit N`. Брокера нет.

## 6. Настройки и служебное

| Таблица | Назначение |
|---|---|
| `setting` | key, scope (`global`/`warehouse:<id>`/`op:<kind>`), value jsonb, rev — настройки ТСД из веб-панели; профиль задаёт значения по умолчанию |
| `scanner_preset` | vendor, model_pattern, actions, extras, confirmed, rev — пресеты сканеров, правятся без выпуска APK |
| `apk_release` | version_code, version_name, file_path, sha256, is_current, uploaded_at |
| `audit_log` | кто и что поменял в панели |
| `schema_migration` | номер и время накатанных миграций |

## 7. Что получает ТСД (снимок и дельты)

ТСД хранит у себя курсор (пара «номер транзакции `rev_xid` + `rev`», ADR-0006: без пропусков при параллельных транзакциях). `GET /api/v1/sync?since=<cursor>` отдаёт изменения справочников «своих» данных, пользователей (с хешем PIN — вход без сети), настроек и пресетов, порциями до 5 000 строк с `has_more`. Задание при взятии в работу скачивается **целиком**: строки + штрихкоды и упаковки товаров этого задания, — чтобы отбор шёл без сети. Остальные штрихкоды ищутся онлайн (`GET /api/v1/barcodes/<value>`).

## 8. Объёмы и индексы (под бюджет p95 ≤ 100 мс)

- `barcode(value)` unique — поиск скана; `item` trigram по `search_text` — поиск по названию/артикулу.
- `scan_event(line_id, id)` и частичный `scan_event(line_id, id) where kind in ('set_qty','reset_line') and not undone and reject is null` — пересчёт факта (миграция 0005); `scan_event(received_at)` — чистка истории.
- Каждый новый запрос — с `EXPLAIN` в отчёте этапа; тест со счётчиком запросов на 10 и 10 000 строках.
- Ожидаемые объёмы: до 100 000 товаров и 300 000 штрихкодов (из плана, этап 2), инвентаризация на 20 000 строк с 10 ТСД.
