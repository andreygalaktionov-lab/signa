# Контракт ТСД ↔ служба, v1 — черновик (21.12.2026)

Правило версий: в v1 поля можно **добавлять**; удалять и менять смысл — только в `/api/v2` через решение в `docs/adr/`. Клиент игнорирует незнакомые поля. После одобрения этот документ переводится в `tsd-api-v1.yaml` (OpenAPI) с примером JSON на каждый метод.

## Транспорт и защита (ADR-0005)

- HTTPS на адрес и порт из QR; сертификат службы закреплён по отпечатку SHA-256 из QR.
- Каждый запрос, кроме `pair` и `apk`, подписан ключом устройства (ECDSA P-256, Android Keystore):

```
X-Signa-Device: <device uuid>
X-Signa-Seq:    <монотонный номер запроса устройства>
X-Signa-Sig:    base64(ECDSA_P256_SHA256( METHOD \n PATH?QUERY \n SEQ \n hex(sha256(body)) ))
```
Служба отклоняет запрос, если `seq ≤ last_seq` устройства (повтор), подпись не сходится или устройство отключено.
- Ответы — JSON, `Content-Encoding: gzip` для больших; даты — ISO 8601 UTC; количества — строкой-десятичным (`"12.5"`), чтобы не терять точность.

## Ошибки

```json
{ "error": { "code": "task_taken", "message_key": "err.task_taken", "args": { "by": "Алишер", "device": "ТСД-3" } } }
```
`message_key` — ключ словаря ТСД (текст на языке пользователя рисует ТСД). Коды v1: `bad_signature`, `replay`, `device_disabled`, `license_exceeded`, `pairing_expired`, `task_taken`, `task_changed`, `task_cancelled`, `not_found`, `validation`, `disk_full`, `internal`.

## Методы

### Подключение и обновление
| Метод | Что делает |
|---|---|
| `GET /apk/{token}` | скачать APK (одноразовая ссылка из QR панели, без подписи) |
| `POST /api/v1/pair` | подключение: `{ code, public_key, model, android, app_version }` → `{ device_uuid, name, server_cert_sha256 }`. `license_exceeded`, если слотов нет |
| `GET /api/v1/app/version` | актуальная версия приложения `{ version_code, version_name, sha256, url }` |

QR подключения: `signa://pair?h=<host:port>&c=<код>&fp=<sha256 сертификата>` (код одноразовый, 10 минут).

### Синхронизация справочников
`GET /api/v1/sync?since=<cursor>&limit=5000` → (курсор — непрозрачная строка `"<xid>-<rev>"`, первый запрос `since=0`; ADR-0006)
```json
{
  "cursor": "48211-18734", "has_more": false,
  "users":     [{ "uuid": "…", "name": "Алишер", "role": "picker", "pin_hash": "pbkdf2$…", "lang": "uz", "deleted": false }],
  "settings":  [{ "key": "qty_input", "scope": "op:shipment", "value": "scan_plus_one" }],
  "presets":   [{ "vendor": "urovo", "actions": ["android.intent.ACTION_DECODE_DATA"], "extras": ["barcode_string"] }],
  "items":     [], "packages": [], "barcodes": []
}
```
Справочники товаров на ТСД целиком не грузятся (до 300 000 штрихкодов) — только по заданиям; `items/barcodes` здесь пустые, пока не включён режим «полная копия на ТСД» (решение после замеров).

### Задания
| Метод | Что делает |
|---|---|
| `GET /api/v1/tasks?kind=shipment&since=<cursor>` | список: номер, контрагент, дата, строк, % выполнения, статус, исполнитель |
| `POST /api/v1/tasks/{uuid}/take` | взять в работу → полное задание (ниже). `task_taken`, если один исполнитель и задание занято |
| `POST /api/v1/tasks/{uuid}/release` | выйти не завершив → `paused` |
| `GET /api/v1/tasks/{uuid}?version=<n>` | обновление задания, если изменилось в источнике (`task_changed` в ответе на сканы — сигнал запросить) |
| `POST /api/v1/tasks/{uuid}/finish` | завершить: `{ uuid, confirmed_discrepancies: [...] }` → результат ложится в `outbox`; повтор с тем же uuid — тот же ответ |

Полное задание:
```json
{
  "uuid": "…", "version": 3, "kind": "shipment", "number": "ЗК-000123", "counterparty": "ООО Бахор",
  "settings": { "qty_input": "scan_plus_one", "short": "confirm_senior", "over": "forbid", "foreign": "forbid", "show_plan": true },
  "lines":    [{ "id": 991, "item": 501, "variant": null, "package": 1, "plan": "12", "fact": "4" }],
  "items":    [{ "id": 501, "code": "00-0501", "article": "A-17", "name": "Сок Bahor 1 л", "uses_marking": true }],
  "packages": [{ "id": 1, "item": 501, "name": "шт", "factor": "1" }, { "id": 2, "item": 501, "name": "короб × 12", "factor": "12" }],
  "barcodes": [{ "value": "4780000005012", "item": 501, "package": 1 }, { "value": "14780000005019", "item": 501, "package": 2 }]
}
```

### Сканы
`POST /api/v1/scans` — пачка до 500 событий, строго по возрастанию `seq` устройства:
```json
{ "events": [
  { "uuid": "…", "seq": 1041, "task": "…", "line": 991, "user": "…", "kind": "scan",
    "raw": "0104780000005012215Fh3kQ…\u001d91EE07\u001d92…", "code_type": "datamatrix",
    "item": 501, "package": 1, "qty": "1", "marking": "0104780000005012215Fh3kQ…", "t": "2026-12-21T09:15:02.120Z" }
]}
```
Ответ: `{ "accepted_to_seq": 1041, "facts": [{ "line": 991, "fact": "5" }], "task_version": 3, "rejected": [] }`.
- Повтор той же пачки — тот же ответ, без дублей.
- `rejected` — события, которые служба не приняла с причиной (например, код маркировки уже отсканирован на другом ТСД в этом задании); ТСД показывает их кладовщику.
- Виды событий: `scan`, `set_qty` (ручная правка, по роли), `reset_line` («обнулить и пересчитать», старший), `undo` (отмена последнего скана).

### Справочные
| Метод | Что делает |
|---|---|
| `GET /api/v1/barcodes/{value}` | товар по чужому штрихкоду (не из задания) |
| `GET /api/v1/items?q=<текст>` | поиск по названию/артикулу (сбор ШК, карточка) |
| `GET /api/v1/items/{id}/card` | карточка: упаковки, штрихкоды, остаток (из копии или из 1С с ограничением 2 с — пометка `stock_source`, `stock_at`) |
| `POST /api/v1/barcodes` | привязать штрихкод (сбор ШК): `{ uuid, value, item, variant, package }` → `barcode_taken`, если принадлежит другому товару (перепривязка — роль старшего) |

### Устройство
| Метод | Что делает |
|---|---|
| `POST /api/v1/device/heartbeat` | `{ unsent, app_version, scanner_preset, battery }` — для панели «Устройства» |
| `POST /api/v1/device/diagnostics` | журнал «что присылает сканер» — в панель «Модели сканеров» |

## Бюджеты
p95 ≤ 100 мс на любой метод при 100 ТСД; пачка 500 сканов ≤ 1 с; `take` задания на 300 строк ≤ 300 мс.
