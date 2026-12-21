# Signa — приложение ТСД (продукт)

Kotlin, классические View (замер пробника на iData K3S: скан → экран p95 51 мс против 88–90 мс Compose), Room
(WAL, `synchronous=FULL`), CameraX + ML Kit 17.3.0 (bundled). Пакет `uz.signa.tsd`, minSdk 26, target/compileSdk 36.
Работает на ТСД (аппаратный сканер — главный) и на смартфонах (камера, групповое чтение DataMatrix).
Ставится рядом с пробником (`uz.signa.spike`).

**С этапа 4 работает со службой** (`contracts/tsd-api-v1.md`): экран входа → «Подключить к службе ›» → скан QR из
панели («Устройства» → «Подключить ТСД») сканером или камерой. Ключ P-256 — в Android Keystore, TLS — только с
сертификатом, отпечаток которого в QR. После подключения: пользователи и PIN — из панели «Пользователи», задания —
со службы, сканы уходят в фоне (очередь, пачки ≤ 500), внизу экрана — «Всё отправлено / Не отправлено: N / Нет связи».
Отключение — меню «Подключение» на экране операций, нужен PIN администратора.

**Не подключено — демо-режим**: справочник 300 товаров и одна инвентаризация на 24 строки создаются при первом
запуске. Вход: PIN **1234** (Алишер Каримов) или **5678** (Дилноза Юсупова), бейдж — Code128 `SGU00001`.
Коды товаров — те же, что в `tools/spike-tsd/test-barcodes.html` (EAN-13, Code128 `SG…`, DataMatrix по GTIN).

## Сборка

```bash
cd app
export JAVA_HOME=/c/Projects/_tools/jdk21
# local.properties (в git не попадает): sdk.dir=C\:\\Projects\\_tools\\android-sdk
./gradlew testDebugUnitTest      # JVM-тесты
# логика приложения против настоящей службы (свежий QR из панели; PIN — необязательно):
SIGNA_E2E_QR="signa://pair?..." SIGNA_E2E_PIN=4821 ./gradlew testDebugUnitTest --tests '*ServiceE2eTest*'
./gradlew assembleRelease        # build/outputs/apk/release/signa-tsd-release.apk (R8, подпись отладочным ключом)
```

Версии — как в пробнике: Gradle 9.9.4, AGP 9.5.3 (встроенный Kotlin 2.5.0), KSP 2.3.16, Room 2.8.5, CameraX 1.7.0;
WorkManager 2.12.0 (обмен в фоне). Схемы Room — `schemas/` (миграция 1 → 2 автоматическая, `data/Migrations.kt`).
Шрифт Manrope (OFL 1.1, `res/raw/ofl_manrope.txt`) — статические начертания 400/600/700/800 из `Manrope[wght].ttf`.

## Пакеты

| Пакет | Что | Тесты |
|---|---|---|
| `scan` | ввод сканера без зависимостей от приложения: пресеты рассылок производителей, разбор extras, «сканер-клавиатура» (Ctrl+] → GS, медленный набор — нажатия экрану), нормализация и восстановление GS, защита от двойного скана; `ScannerInput` — подключение к экрану | `GsTest`, `KeyboardWedgeTest`, `ScanExtrasTest` |
| `codes` | фильтр мусорных кодов — построчный порт `service/src/Signa.Exchange/Codes/BarcodeValidator.cs` (менять оба файла вместе) | `BarcodeValidatorTest` (случаи и корпус VTcloud службы) |
| `domain` | пересчёт (`InventoryCounter`), сбор ШК (`CollectSession`), события журнала, номер устройства, UTC | `InventoryCounterTest`, `CollectSessionTest`, `OutboxTest` |
| `data` | Room: справочник (с упаковками), задания, журнал сканов = outbox (uuid, монотонный seq, время UTC, отказ службы), демо-данные; `Repository` — единственный писатель (поток `signa-db`), применяет sync порциями по 300 строк | `DemoSeedTest` |
| `net` | QR подключения, подпись запроса (ECDSA P-256), закрепление сертификата, клиент API (несколько адресов), ключ в Keystore | `SignerTest` (векторы общие со службой), `PairingQrTest`, `PinnedTlsTest` |
| `sync` | разбор ответов, синхронизация base/catalog по курсорам, задания (take/release), очередь отправки (`OutboxSender`), heartbeat и журнал; `NetLoop` — цикл на потоке `signa-net` (5 с при открытом приложении), `SyncWorker` — раз в 15 мин в фоне | `OutboxSenderTest` (поддельная HTTPS-служба), `ServiceE2eTest` (настоящая служба) |
| `camera` | ML Kit, видоискатель, накопление кодов по кадрам | `PreviewMapperTest`, `CodeAccumulatorTest` |
| `update` | обновление из приложения — перенесено из пробника как есть (источник позже — служба) | `UpdateProtocolTest` |
| `metrics` | замеры скан → экран и записи в базу (экран «Замеры») | `HistogramTest` |
| `ui` | экраны по макетам: вход, подключение, операции, список инвентаризаций, инвентаризация, сбор ШК, камера, замеры | — (проверка на ТСД) |

Путь скана: рассылка/клавиатура → `Gs.normalize` → защита 300 мс → фильтр → решение в памяти → **запись события и факта
одной транзакцией** (поток `signa-db`) → экран → звук. Сканы, пришедшие до загрузки задания, ждут в очереди.
Сеть на этом пути не участвует: после записи — только `NetLoop.kick()` (отправка через 1,5 с на потоке `signa-net`).
