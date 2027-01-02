# Контракт ТСД ↔ служба, v1 (21.12.2026; реализован на этапе 3, уточнения — `docs/adr/0007-tsd-api-stage3.md`)

Правило версий: в v1 поля можно **добавлять**; удалять и менять смысл — только в `/api/v2` через решение в `docs/adr/`. Клиент игнорирует незнакомые поля и показывает незнакомый код ошибки как общую ошибку. После одобрения этот документ переводится в `tsd-api-v1.yaml` (OpenAPI) с примером JSON на каждый метод.

Реализация: `service/src/Signa.Service/Api/`. Эталонный клиент — эмулятор ТСД `service/src/Signa.Emulator` (подпись, очередь, курсоры написаны по этому документу, без кода службы).

## Транспорт и защита (ADR-0005, ADR-0007 §1)

- HTTPS на адрес и порт из QR; сертификат службы закреплён по отпечатку SHA-256 (от DER сертификата) из QR — имя и цепочка не проверяются.
- Каждый запрос, кроме `pair` и `apk`, подписан ключом устройства (ECDSA P-256, Android Keystore):

```
X-Signa-Device: <device uuid>
X-Signa-Seq:    <номер запроса устройства, с 1>
X-Signa-Sig:    base64(ECDSA_P256_SHA256( METHOD \n PATH?QUERY \n SEQ \n hex(sha256(body)) ))
```
  - `METHOD` — заглавными; `PATH?QUERY` — ровно как в строке запроса HTTP (процентная кодировка как у клиента); `hex` — нижний регистр; у GET тело пустое.
  - Подпись — DER (как отдаёт `Signature("SHA256withECDSA")` Android) или 64 байта `r‖s`.
  - `seq` принимается, если он больше последнего или ещё не встречался среди 64 предыдущих (параллельные запросы одного ТСД). **Повтор запроса после обрыва — новый seq, то же тело**; идемпотентность — по uuid в теле.
  - Служба отклоняет запрос: подпись не сходится или заголовков нет — `bad_signature`; seq уже был или старше окна — `replay`; устройство отключено — `device_disabled`; устройства нет в базе — `device_unknown` (подключить заново).
- Ответы — JSON, имена полей snake_case, пустые поля не пишутся; даты и время — ISO 8601 UTC; количества — строкой-десятичным (`"12.5"`); при чтении служба принимает количество и строкой, и числом.
- Тело запроса — до 4 МБ.

## Ошибки

```json
{ "error": { "code": "task_taken", "message_key": "err.task_taken", "args": { "by": "Алишер", "device": "ТСД-3" } } }
```
`message_key` — ключ словаря ТСД (текст на языке пользователя рисует ТСД). Для кодов, не прошедших фильтр, `message_key` — причина фильтра (`code.url`, `code.qr`, `code.check_digit`, `code.length`, `code.not_gs1`, `code.sscc`, `code.text`, `code.type`, `code.empty`) — тот же словарь, что в Excel.

| Код | HTTP | Когда |
|---|---|---|
| `bad_signature` | 401 | подпись не сходится, нет заголовков |
| `replay` | 401 | seq уже был или старше окна 64 |
| `device_unknown` | 401 | устройства нет в базе |
| `device_disabled` | 403 | устройство отключено в панели |
| `forbidden` | 403 | действие не по роли или запрещено настройкой (в отказах сканов; `message_key` — `err.forbidden` или `err.manual_qty_forbidden`) |
| `not_found` | 404 | задание, строка, товар, штрихкод (`args.what`) |
| `pairing_expired` | 410 | код подключения неверный, истёк или уже использован другим ключом |
| `task_taken` | 409 | задание с одним исполнителем занято другим ТСД |
| `task_closed` | 409 | задание завершено (`args.status`) |
| `task_cancelled` | 409 | задание отменено |
| `task_changed` | 409 | (зарезервирован: изменение задания в источнике) |
| `shortage_forbidden` | 409 | `finish`: есть недостача, а настройка операции «Недобор» — запретить завершение (`args.lines` — товаров с недостачей); задание остаётся открытым |
| `foreign_forbidden` | — | в `rejected`: товар не из задания, а настройка «Товар не из задания» — запретить |
| `barcode_taken` | 409 | штрихкод принадлежит другому товару (`args.item`) |
| `validation` | 400 | неверный запрос (`args.what`, `args.field`) или код не прошёл фильтр |
| `too_many` | 429 | больше 10 неудачных `pair` за минуту с адреса |
| `starting` | 503 | база ещё поднимается |
| `disk_full` | 507 | нет места |
| `internal` | 500 | ошибка службы (подробности — в журнале службы) |
| `license_exceeded` | — | (лицензии — позже) |

Коды, которые встречаются только в `rejected` ответа на сканы: `duplicate`, `marking_duplicate`, `undo_not_found`, `undo_foreign`, `undo_invalid`, `undo_already`, `foreign_forbidden`, плюс `validation`, `not_found`, `forbidden`, `task_closed`, `task_cancelled`.

## Методы

### Подключение и обновление
| Метод | Что делает |
|---|---|
| `GET /apk/{token}` | скачать APK (одноразовая ссылка из QR панели, без подписи) — этап 5 |
| `POST /api/v1/pair` | подключение: `{ code, public_key, model, android, app_version }` → `{ device_uuid, name, server_cert_sha256, server_time }` |
| `GET /api/v1/app/version` | актуальная версия приложения `{ version_code, version_name, sha256, url }` — этап 5 |

- `public_key` — SubjectPublicKeyInfo (DER) в base64 (`PublicKey.getEncoded()`), только P-256.
- Без QR вместо `code` передаётся `proof`, в ответе — `proof` службы (ADR-0010); сам код в этом случае не передаётся.
- Повтор `pair` с тем же кодом и тем же ключом, пока код не истёк, возвращает то же устройство.

QR подключения: `signa://pair?v=1&h=<host:port>[,<host:port>…]&c=<код>&fp=<sha256 сертификата>`. Адресов может быть несколько (через запятую) — ТСД пробует по порядку. Код — 10 знаков Crockford base32, одноразовый, 10 минут; в панели он показан и текстом `XXXXX-XXXXX` для ручного ввода (ввод без учёта регистра, дефис и пробелы игнорируются, `O→0`, `I/L→1`).

### Синхронизация справочников
`GET /api/v1/sync?since=<cursor>&limit=5000&scope=base|catalog` (курсор — непрозрачная строка `"<xid>-<rev>"`, первый запрос `since=0`; ADR-0006). Два потока со своими курсорами (ADR-0007 §6):

`scope=base` (по умолчанию) — всегда:
```json
{
  "cursor": "48211-18734", "has_more": false, "scope": "base", "server_time": "2026-12-21T09:15:02.120Z",
  "warehouses": [{ "id": 1, "name": "Основной склад", "deleted": false }],
  "users":     [{ "uuid": "…", "name": "Алишер", "role": "picker", "pin_hash": "pbkdf2$20000$<соль>$<хеш>", "badge_hash": "<sha256 hex>", "lang": "uz", "deleted": false }],
  "settings":  [{ "key": "warehouse.timezone", "scope": "global", "value": "Asia/Tashkent" }],
  "presets":   [{ "id": 3, "vendor": "urovo", "model_pattern": "DT40", "actions": ["android.intent.ACTION_DECODE_DATA"], "extras": ["barcode_string"], "confirmed": true, "deleted": false }],
  "tasks":     [{ "uuid": "…", "kind": "inventory", "number": "ИНВ-7", "date": "2026-12-21", "warehouse": 1, "counterparty": null, "status": "new", "version": 1, "multi_executor": true }]
}
```
`scope=catalog` — полная копия справочника, если ТСД держит его у себя (решение — после замеров на ТСД):
```json
{ "cursor": "…", "has_more": true, "scope": "catalog", "server_time": "…",
  "items":    [{ "id": 501, "code": "00-0501", "article": "A-17", "name": "Сок Bahor 1 л", "unit": "шт", "uses_marking": false, "deleted": false, "measured": false }],
  "packages": [{ "id": 2, "item": 501, "name": "короб", "factor": "12", "deleted": false }],
  "barcodes": [{ "id": 77, "value": "4780000005019", "item": 501, "package": null, "deleted": false }] }
```
- `measured` — мерная ли единица товара: признак из 1С, главнее названия. Нет поля (товары из Excel) — ТСД решает по названию единицы.
- Строка, изменённая позже, приходит снова в последнем состоянии; удаление — `deleted: true`.
- Настройка без строки в `settings` — значение по умолчанию. `warehouse.timezone` по умолчанию `Asia/Tashkent`; `tsd.show_plan_default` (true/false) по умолчанию `false`.
- Настройки операции (этап 4b, панель «Настройки»): `scope = "op:<вид задания>"`, значение — строка JSON. Сейчас в панели только `op:inventory`:

| `key` | Значения | По умолчанию (инвентаризация) | Что делает |
|---|---|---|---|
| `manual_qty` | `forbid` / `all` | `all` | можно ли `set_qty`; от роли не зависит (ADR-0009). Прежнее `senior` читается как значение по умолчанию |
| `shortage` | `allow` / `forbid` | `allow` | `forbid` — `finish` при недостаче отклоняется (`shortage_forbidden`) |
| `foreign` | `forbid` / `warn` | `warn` | `forbid` — скан или правка товара не из задания отклоняются (`foreign_forbidden`); `warn` — принимаются, новая строка |

  Отгрузка (`op:shipment`, ADR-0013): `over` = `forbid` (по умолчанию) / `warn` — больше плана; `comment` = `off` (по умолчанию) / `on` — предлагать комментарий при завершении; `shortage` = `allow`; `foreign` = `forbid`. Приёмка (`op:receipt`, ADR-0014): те же ключи, `over` = `warn`, `foreign` = `warn`.

  Незнакомое значение — по умолчанию. Те же значения — в `task.settings` полного задания (`manual_qty`, `shortage`, `foreign`); `task.settings` в `take` — снимок, ТСД берёт настройки из sync.
- Пользователи (панель «Пользователи»): `role` — `picker` (кладовщик), `admin`; `senior` может встретиться в старых базах, права — как у `picker` (ADR-0009); `pin_hash` — PBKDF2-HMAC-SHA256 `pbkdf2$<итераций>$<соль base64>$<хеш base64>` (PIN 4–6 цифр, ТСД проверяет без сети); `badge_hash` — SHA-256 hex кода бейджа (без пробелов по краям). Отключённый в панели пользователь приходит с `deleted: true`.
- Задание в sync — только заголовок; строки — в `take`. Факты в sync не приходят.

### Задания
| Метод | Что делает |
|---|---|
| `GET /api/v1/tasks?kind=inventory` | открытые задания (`new`, `in_progress`, `paused`): `uuid, kind, number, date, warehouse, counterparty, status, version, multi_executor, lines, fact, plan` (план — только если `show_plan`), `executors` (`"ТСД-3 / Алишер"`) |
| `POST /api/v1/tasks/{uuid}/take` | `{ user? }` → полное задание (ниже). Повтор тем же ТСД — можно. `task_taken`, если исполнитель один и задание занято; `task_closed` / `task_cancelled` |
| `POST /api/v1/tasks/{uuid}/release` | выйти не завершив → `{ uuid, status }`; если исполнителей не осталось — `paused` |
| `GET /api/v1/tasks/{uuid}?version=<n>` | полное задание; если версия та же — `{ uuid, version, status, unchanged: true }` |
| `GET /api/v1/tasks/{uuid}/discrepancies?user=` | сводка расхождений (этап 4b) — ниже |
| `POST /api/v1/tasks/{uuid}/finish` | `{ uuid, user?, confirmed_discrepancies: [line id] }` → `{ uuid, status, finished_at, lines: [{ line, plan, fact }] }`; результат ложится в `outbox`; повтор с тем же uuid — тот же ответ; другим uuid — `task_closed`. Настройка «Недобор: запретить» и есть недостача — `shortage_forbidden` (409). `confirmed_discrepancies` — строки, которые кладовщик подтвердил на сводке; служба их сохраняет (`task_line.confirmed_*`, `audit_log task.finish`), но не требует: при нескольких исполнителях факт мог измениться после сводки |
| `POST /api/v1/collections` | документ «Сбор ШК», созданный на ТСД: `{ uuid, number? }` → полное задание вида `collect`; идемпотентно по uuid |

Полное задание:
```json
{
  "uuid": "…", "version": 3, "kind": "inventory", "number": "ИНВ-7", "date": "2026-12-21", "warehouse": "Основной склад", "counterparty": null,
  "status": "in_progress", "multi_executor": true,
  "settings": { "show_plan": false, "foreign": "allow", "qty_input": "scan_plus_one" },
  "lines":    [{ "id": 991, "item": 501, "package": null, "fact": "4", "removed": false }],
  "items":    [{ "id": 501, "code": "00-0501", "article": "A-17", "name": "Сок Bahor 1 л", "unit": "шт", "uses_marking": true, "measured": false }],
  "packages": [{ "id": 2, "item": 501, "name": "короб", "factor": "12" }],
  "barcodes": [{ "id": 77, "value": "4780000005019", "item": 501, "package": null }, { "id": 78, "value": "4780000005026", "item": 501, "package": 2 }],
  "executors": [{ "device": "ТСД-3", "user": "Алишер" }]
}
```
- `plan` в строке есть, только если `settings.show_plan = true` (у инвентаризации по умолчанию — слепой пересчёт). Строка с `package: null` — в базовых единицах.
- `lines[].added: true` — строка добавлена сканом («товар не из задания»: нет плана и строки документа); у строк документа поля нет.

Отгрузка (`kind: "shipment"`, с 0.8.0) и приёмка (`kind: "receipt"`, с 0.9.0):
- Один исполнитель. Пока задание у другого ТСД, `take`, сканы и `finish` отклоняются с `task_taken` (`args.device`, `args.by`).
- При `over = forbid` скан, правка или отмена, после которых факт строки стал бы больше плана, — `over_forbidden`; уменьшить лишнее можно. `finish` при лишнем — тоже `over_forbidden` (409, `err.over_finish`), задание остаётся открытым.
- `over = forbid` не действует на строки не из документа: их разрешает `foreign`. При `foreign = warn` они завершать не мешают.
- `finish` принимает необязательный `comment` (до 500 знаков).
- Строка, убранная из документа, по которой уже есть факт, приходит с `removed: true`; в сводке она `foreign`.
- Версия задания в `sync` больше той, что на ТСД, — перечитать `GET /tasks/{uuid}`.

Сводка расхождений (`GET /tasks/{uuid}/discrepancies`) — ТСД запрашивает её после «Завершить», поэтому план в ней есть **и при `show_plan = false`**; запрос пишется в `audit_log` (`task.summary`, ТСД и `user`) и виден в истории задания в панели:
```json
{ "uuid": "…", "status": "in_progress", "version": 3, "shortage": "forbid", "foreign": "warn", "blocked": "err.shortage_forbidden",
  "total": 24, "matched": 21,
  "lines": [{ "item": 501, "kind": "shortage", "plan": "5", "fact": "1", "lines": [991] },
            { "item": 502, "kind": "surplus",  "plan": "10", "fact": "12", "lines": [992, 993] },
            { "item": 503, "kind": "foreign",  "fact": "2", "lines": [994] }] }
```
- По товару в базовых единицах (строки товара по упаковкам сложены с коэффициентом); `lines` — id строк товара, их ТСД присылает в `confirmed_discrepancies`.
- `kind`: `shortage` (факт < плана), `surplus` (факт > плана), `foreign` (все строки товара добавлены сканом и факт > 0). Строка документа без плана расхождением не считается.
- `total` — товаров из документа, `matched` — из них без расхождения; `blocked` — `message_key`, если завершение запрещено настройкой (иначе поля нет).
- Настройки задания: `task.settings` поверх значений по умолчанию вида задания.

### Сканы
`POST /api/v1/scans` — пачка от 1 до 500 событий, строго по возрастанию `seq` события (свой счётчик устройства, не seq запроса), uuid в пачке не повторяются (иначе вся пачка — `validation`, 400):
```json
{ "events": [
  { "uuid": "…", "seq": 1041, "kind": "scan", "task": "…", "user": "…",
    "raw": "0104780000005019215Fh3kQ\u001d93EE07", "code_type": "datamatrix", "qty": "1", "t": "2026-12-21T12:15:02.120+03:00" },
  { "uuid": "…", "seq": 1042, "kind": "undo", "undo_of": "<uuid события 1041>", "task": "…", "t": "…" },
  { "uuid": "…", "seq": 1043, "kind": "set_qty", "task": "…", "line": 991, "item": 501, "qty": "7", "user": "…", "t": "…" },
  { "uuid": "…", "seq": 1044, "kind": "reset_line", "task": "…", "item": 503, "user": "…", "t": "…" }
]}
```
Ответ:
```json
{ "accepted_to_seq": 1044,
  "facts": [{ "task": "…", "line": 991, "item": 501, "fact": "7" }],
  "tasks": [{ "uuid": "…", "version": 3, "status": "in_progress" }], "task_version": 3,
  "rejected": [{ "uuid": "…", "seq": 1041, "code": "marking_duplicate", "message_key": "err.marking_duplicate", "args": { "device": "ТСД-2" } }],
  "without_item": [] }
```
- Все события до `accepted_to_seq` обработаны — приняты или окончательно отклонены (отклонённые тоже сохраняются) — ТСД удаляет их из очереди и показывает кладовщику `rejected`.
- Повтор той же пачки — тот же ответ, без дублей (по uuid и по (устройство, seq)). Факты — текущие.
- `code_type`: `ean13`, `ean8`, `upca`, `upce`, `itf`, `code128`, `gs1_128`, `datamatrix`, `qr`, `other`; пусто — неизвестно.
- Товар и строку определяет служба по коду (фильтр + справочник); `item`, `package`, `line` (у `scan`), `marking` из события — подсказка. Код маркировки — `qty` 1, один раз в задании (`marking_duplicate`); пачка определяется по GTIN + серийному номеру (AI 01 + AI 21), а не по строке кода: с GS и без, с ведущим GS — одна пачка (ADR-0007 §3).
- Код не из справочника — скан принят, uuid в `without_item`, код — в «Штрихкодах без товара». Код не прошёл фильтр — `validation` с причиной в `message_key`.
- Строка для скана: та же упаковка → строка в штуках (`qty × коэффициент`) → новая строка без плана (инвентаризация, товар не из задания).
- `t` — время ТСД со смещением; хранится момент UTC и отдельно смещение ТСД; без смещения — UTC.
- Виды событий: `scan`, `set_qty` (абсолютное значение строки; можно ли — настройка `manual_qty`, по умолчанию можно всем), `reset_line` (= 0, **любой пользователь**, этап 4b), `undo` (`undo_of`: своё событие `scan`/`set_qty`/`reset_line`, один раз). Факт строки = последняя действующая правка + действующие сканы после неё по порядку прихода. Правила — ADR-0007 §3–4.
- `set_qty` / `reset_line`: строка — по `line`; если `line` нет (строка добавлена на ТСД, id службы ТСД ещё не знает) — по `item`: строка товара в базовых единицах, а если её нет — новая строка «не из задания» (по настройке `foreign`). Кто и с какого ТСД правил — `scan_event` (`user_id`, `device_id`, время) и «История правок» на странице задания в панели.
- Задание `finished` и т. п. — `task_closed`; сканы в `new` / `in_progress` / `paused` принимаются.

### Справочные
| Метод | Что делает |
|---|---|
| `GET /api/v1/barcodes/{value}?code_type=` | товар по штрихкоду (код проверяется фильтром, у кода маркировки ищется GTIN): `{ value, item: {…}, package: {…} или null, warning }`; `not_found` |
| `GET /api/v1/items?q=<текст>&limit=50` | поиск по названию / артикулу / коду (от 2 знаков, без учёта регистра и пробелов) |
| `GET /api/v1/items/{id}/card` | карточка: упаковки, штрихкоды, остаток — вместе с 1С (этапы 6–7) |
| `POST /api/v1/barcodes` | привязать штрихкод (сбор ШК): `{ uuid, value, code_type?, item, package?, user? }` → `{ uuid, value, item, package, status: "bound" или "exists" }`; `barcode_taken`, если принадлежит другому товару (перепривязка — роль старшего, позже). Идемпотентно по uuid; у кода маркировки привязывается GTIN; код уходит из «Штрихкодов без товара» |

### Устройство
| Метод | Что делает |
|---|---|
| `POST /api/v1/device/heartbeat` | `{ unsent, app_version, scanner_preset, battery, model, android, t, tz, last_error }` → `{ server_time, clock_skew_ms }` — для панели «Устройства»; `clock_skew_ms` = время службы − `t` |
| `POST /api/v1/device/diagnostics` | `{ entries: [{ t, kind, data }] }` (до 100 записей; `data` — любой JSON) → `{ accepted }`. `kind: "error"` обновляет «последнюю ошибку». Хранятся последние 500 записей на устройство |

## Бюджеты
p95 ≤ 100 мс на любой метод при 100 ТСД; пачка 500 сканов ≤ 1 с; `take` задания на 300 строк ≤ 300 мс. Замеры — `docs/reports/stage-3.md`.

## Изменения в 0.4.0 (ADR-0009)
`manual_qty`: значение `senior` убрано, по умолчанию `all`. Роль `senior` больше не назначается. Код без единой цифры отклоняется фильтром (`code.text`).

## Изменения на этапе 4b
Добавлено: настройки операции `op:inventory` (`manual_qty`, `shortage`, `foreign`) в sync base и в `task.settings`; `lines[].added`; `GET /tasks/{uuid}/discrepancies`; у `set_qty`/`reset_line` — поле `item` (строка по товару, если нет `line`); коды `shortage_forbidden`, `foreign_forbidden`, ключ `err.manual_qty_forbidden`.
Смысл изменён (ТСД этих событий ещё не отправляли): `reset_line` — любой пользователь (было: только `senior`/`admin`); `set_qty` — по настройке `manual_qty` (было: любой); значение `task.settings.foreign` — `warn`/`forbid` (было `allow`/`forbid`; ТСД 0.2.0 его не читал). Подтверждения старшего при завершении нет (решение владельца): ни поля, ни кода.

## Изменения на этапе 4
Поля добавлены: `users[].badge_hash`; настройка `tsd.show_plan_default` в `settings` (панель «Настройки»). `settings.show_plan` задания = своё значение задания (панель, колонка Excel «Показывать план») или эта настройка; при её изменении версия открытых инвентаризаций без своего значения растёт.

## Изменения на этапе 3 (ADR-0007)
Поля добавлены (0.7.0): у события `scan` — `item`, товар, который засчитал ТСД. Служба смотрит на него, только когда штрихкод подходит нескольким товарам; без него или с устаревшим такой скан уходит в «Без товара». В `barcodes` один `value` может встретиться у разных `item`: ключ на ТСД — пара «код — товар». Настройка `external_address` (`scope: global`) — внешний адрес `адрес:порт`, пусто — убран. Порт API из интернета отвечает только на `/api/v1`. Ответы сжимаются (`Accept-Encoding: gzip`).

Поля добавлены: `pair.server_time`; `sync.scope`, `sync.server_time`, `warehouses`, потоки `scope=base|catalog` со своими курсорами; в задании — `date`, `warehouse`, `status`, `multi_executor`, `executors`, `lines[].removed`; в ответе на сканы — `facts[].task/item/package`, `tasks`, `without_item`; у событий — `undo_of`; `heartbeat.model/android/t/tz/last_error` и ответ `{ server_time, clock_skew_ms }`; `POST /collections`; `barcodes.status`, `barcodes.code_type`.
Смысл уточнён (клиентов ещё не было): формат подписи и ключа (DER, SPKI), окно seq, повтор — новый seq; несколько адресов в QR; служба сама определяет товар и строку по коду; повтор маркировки — по GTIN + серийному номеру; отклонённые события сохраняются; `accepted_to_seq`; правила отмены; время UTC + смещение ТСД; план скрыт при `show_plan = false`; `GET /tasks` без `since`; новые коды ошибок. Пример EAN в прежней версии (`4780000005012`) имел неверную контрольную цифру — заменён на `4780000005019`.
