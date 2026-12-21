# Служба Signa (C#, .NET 10)

Служба Windows: встроенный PostgreSQL, миграции, журнал, `/health`, веб-панель, API ТСД (`contracts/tsd-api-v1.md`, ADR-0007).

| Папка | Что внутри |
|---|---|
| `src/Signa.Service` | ASP.NET Core: служба Windows / консоль, Kestrel, `/health`, панель (`Panel/`, тексты — `Resources/Panel*.resx`) |
| `src/Signa.Data` | Npgsql + Dapper: встроенный PostgreSQL (`Postgres/`), миграции (`Migrations/`, SQL — `Migrations/Sql/NNNN_имя.sql`) |
| `src/Signa.Service/Api` | API ТСД на порту `ApiPort`: подпись запросов (`DeviceAuth`), подключение (`Pairing`), sync, задания, приём сканов (`ScanIngest`), устройство |
| `src/Signa.Emulator` | эмулятор ТСД (библиотека для тестов и консоль для стенда): подключение по QR, подпись, очередь сканов, повтор, «нет сети» |
| `src/Signa.Exchange` | Обмен через Excel (`contracts/excel-v1.md`): проверка штрихкодов (`Codes/`), чтение xlsx/csv (`Excel/`), загрузка (`Import/`), выгрузки и шаблоны (`Export/`), тексты файлов — `Resources/Excel*.resx` |
| `tests/Signa.Tests` | xUnit на нативном PostgreSQL (initdb во временную папку, ADR-0002) |

## Бинарники PostgreSQL

В git их нет. Источник — официальный архив **«PostgreSQL Windows x64 binaries» (zip) от EnterpriseDB**, ссылка со страницы
https://www.enterprisedb.com/download-postgresql-binaries (на postgresql.org: Download → Windows → «zip archive of the binaries»).
Нужна только папка `pgsql` из архива (`bin`, `lib`, `share`); pgAdmin, StackBuilder, `doc`, `include`, `symbols` не нужны.

- **Установленная служба:** `pgsql` кладётся рядом с `Signa.Service.exe` (настройка `Signa:Postgres:BinDir`, по умолчанию `pgsql\bin`). Это делает установщик (этап 5).
- **Тесты** ищут бинарники так: переменная `SIGNA_PG_BIN` → `C:\Projects\_tools\pgsql\bin` → `C:\Program Files\PostgreSQL\<самая новая>\bin`.
  На машине разработки сейчас используется `C:\Program Files\PostgreSQL\16\bin` (16.16) — только бинарники; запущенный там экземпляр `postgresql-test16` тесты не трогают.
- Нужно расширение `pg_trgm` (входит в архив, `share\extension`).

## Запуск в консоли (разработка)

```powershell
$env:PATH = "C:\Projects\_tools\dotnet10;$env:PATH"; $env:DOTNET_ROOT = "C:\Projects\_tools\dotnet10"
cd C:\Signa\service
dotnet run --project src\Signa.Service -- --Signa:DataRoot=C:\Projects\_tools\signa-dev --Signa:Postgres:BinDir="C:\Program Files\PostgreSQL\16\bin"
```
Первый запуск: initdb (~10 с), PostgreSQL на `127.0.0.1:7432`, база `signa`, миграции. Дальше:
- панель — http://localhost:7080/ (переключатель Русский / Oʻzbekcha / English в шапке);
- `/health` — http://localhost:7080/health и https://localhost:7443/health (200 = `ok`, 503 = `starting` / `fail`);
- журнал — `<DataRoot>\logs\signa-YYYYMMDD.log`, журнал PostgreSQL — `<DataRoot>\pgdata\log`.

Остановка — Ctrl+C: служба останавливает PostgreSQL (`pg_ctl stop -m fast`). Если процесс убит, PostgreSQL остаётся работать, и следующий запуск его перезапускает.

## Установка службой Windows

Установщик: `tools/installer` (`Signa-Setup-<версия>.exe`, ADR-0008). Он кладёт службу и `pgsql` в `C:\Program Files\Signa`,
регистрирует службу `Signa` (автозапуск, `NT SERVICE\Signa`, перезапуск при сбое), открывает 7080/7443 в брандмауэре.
Вручную (разработка, без установщика) — от администратора:

```powershell
dotnet publish src\Signa.Service -c Release -r win-x64 --self-contained -o C:\Signa-svc
# скопировать папку pgsql (bin, lib, share) в C:\Signa-svc\pgsql
sc.exe create Signa binPath= "C:\Signa-svc\Signa.Service.exe" start= auto obj= "NT SERVICE\Signa"
icacls C:\ProgramData\Signa /grant "NT SERVICE\Signa:(OI)(CI)M"   # папку создать заранее
sc.exe start Signa
```

Приложение ТСД: если рядом со службой лежит `app\signa-tsd.apk` (и `app\version.json` с версией — пишет сборка установщика),
служба раздаёт его с порта панели — `http://<адрес>:7080/app/signa-tsd.apk`; «Устройства» показывают ссылку, QR и версию.

## Настройки (`appsettings.json` рядом со службой)

| Ключ | По умолчанию | Зачем |
|---|---|---|
| `Signa:DataRoot` | пусто = `%ProgramData%\Signa` | кластер (`pgdata`), `logs`, `backups`, `secrets` (пароль PostgreSQL, сертификат), `inbox` (загруженные файлы Excel по хешу, хранятся 30 дней) |
| `Signa:PanelPort` | 7080 | панель, HTTP, только локальная сеть: с публичных адресов — 403 (ADR-0005 п. 4) |
| `Signa:ApiPort` | 7443 | API ТСД, HTTPS с самоподписанным сертификатом; только этот порт можно открывать наружу |
| `Signa:DefaultLanguage` | `ru` | язык панели по умолчанию (выбирается в установщике, ADR-0003) |
| `Signa:Postgres:BinDir` | `pgsql\bin` | бинарники PostgreSQL; относительный путь — от папки службы |
| `Signa:Postgres:Port` | 7432 | порт PostgreSQL, слушает только `127.0.0.1` |
| `Serilog:MinimumLevel` | Information | уровень журнала |

Любой ключ можно переопределить аргументом (`--Signa:PanelPort=8080`) или переменной окружения (`Signa__PanelPort=8080`).

## Сертификат (ADR-0005)

При первом запуске создаётся самоподписанный ECDSA P-256 сертификат на 20 лет: `<DataRoot>\secrets\tls.pfx`. Его SHA-256 (от DER)
виден на главной странице панели, в `/health` (`tls.cert_sha256`) и в журнале при старте — он пойдёт в QR подключения ТСД (`fp=`).
Удалить `tls.pfx` = новый отпечаток = все ТСД придётся подключать заново.

## Миграции

`src/Signa.Data/Migrations/Sql/NNNN_имя.sql`, встроенные ресурсы. При старте: advisory-блокировка, сверка контрольных сумм
накатанных (правка накатанной миграции и база новее службы — отказ стартовать), бэкап `pg_dump -Fc` в `<DataRoot>\backups`
перед накатом на непустую базу, каждая миграция — в своей транзакции вместе с записью в `schema_migration`.
Накатанные миграции не редактируются — только новая миграция со следующим номером.

## Подключение ТСД и эмулятор

Панель → «Устройства» → «Подключить ТСД»: QR живёт 10 минут и подходит одному устройству. В QR — адреса службы
(`h=`: адрес, по которому открыта панель, и сетевые адреса компьютера; если панель открыта через `localhost` — только сетевые адреса),
код и отпечаток сертификата. Порт `ApiPort` (7443) должен быть открыт в брандмауэре Windows.

Проверка без ТСД — эмулятор (текст QR — в панели под картинкой, «Текст QR»):
```powershell
dotnet run --project src\Signa.Emulator -- "signa://pair?v=1&h=192.168.1.10:7443&c=XXXXXXXXXX&fp=<sha256>" 50
```
Он подключается, синхронизируется, берёт первое задание инвентаризации, шлёт 50 сканов его штрихкодов дважды
(проверка идемпотентности), отправляет heartbeat и выходит из задания. Устройство появится в «Устройствах».

Часовой пояс склада — «Настройки» (по умолчанию Asia/Tashkent): в нём панель и Excel показывают время; в базе — UTC.

Кто работает на ТСД — панель → «Пользователи» (имя, PIN 4–6 цифр, роль, бейдж; PIN хранится как PBKDF2, бейдж — как
sha256). ТСД получают пользователей при синхронизации (до 30 с при открытом приложении). Деактивированный пользователь
уходит с ТСД.

План на ТСД: «Настройки» → «Показывать план на ТСД по умолчанию» (по умолчанию выключено — слепой пересчёт); у
отдельного задания — на его странице («Задания» → номер) или колонкой «Показывать план» в Задания.xlsx.

Правка и расхождения (этап 4b): «Настройки» → «Инвентаризация: правка и расхождения» — «Ручная правка количества»
(запрещена / старший / все, по умолчанию старший), «Недобор» (разрешить / запретить завершение, по умолчанию разрешить),
«Товар не из задания» (запретить / с предупреждением, по умолчанию с предупреждением). Хранятся в `setting` со scope
`op:inventory`, доходят до ТСД через sync base. «Обнулить строку» на ТСД может любой. Кто и когда правил строки, показывал
сводку и завершал — «История правок» на странице задания.

## Тесты

```powershell
dotnet build; dotnet test
```
Замеры (`ExchangePerfTests`, `TsdApiPerfTests`) идут в коллекции `perf` после остальных; только они:
`dotnet test --filter "FullyQualifiedName~PerfTests" --logger "console;verbosity=detailed"`.
