# Установщик службы Signa

Один файл `Signa-Setup-<версия>.exe`: служба Windows + встроенный PostgreSQL + APK приложения ТСД. Решения — `docs/adr/0008-installer.md`.
Заменяет тестовый пакет `tools/portable` (start.cmd).

| Файл | Что это |
|---|---|
| `build-installer.ps1` | сборка: publish службы, PostgreSQL, APK + `version.json`, Inno Setup → `out\Signa-Setup-<версия>.exe` |
| `signa.iss` | сценарий Inno Setup: файлы, служба, брандмауэр, проверка портов, обновление, удаление |
| `lang\ru.isl`, `lang\uz.isl`, `lang\en.isl` | тексты мастера (UTF-8 с BOM); ключи одинаковы во всех трёх, узбекский — `TODO uz-review` |
| `verify-install.ps1` | проверка на машине (от администратора): установка → служба → обновление → удаление |
| `out\` | результат сборки, в git не попадает |

## Сборка

Нужно: .NET 10 SDK (`C:\Projects\_tools\dotnet10`), PostgreSQL 16 для Windows (`C:\Program Files\PostgreSQL\16` или папка
`pgsql` из zip EnterpriseDB), Inno Setup 6.7+ (`winget install JRSoftware.InnoSetup`), собранный APK.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\installer\build-installer.ps1
# параметры: -Version 0.5.0  -PgRoot C:\Projects\_tools\pgsql  -Apk <путь>  -NoApk  -OutDir <папка>
```
- Версия по умолчанию — `<Version>` из `service\Directory.Build.props`; она же уходит в службу (`/health` → `version`).
- APK по умолчанию — `C:\Signa\app\build\outputs\apk\release\signa-tsd-release.apk`; версия берётся из
  `output-metadata.json` рядом с ним. Без APK (`-NoApk`) панель на «Устройствах» подскажет, что файла нет.
- PostgreSQL: `bin\*.dll` + `initdb`, `pg_ctl`, `postgres`, `pg_dump`; `lib` без `pgxs`; `share` без `locale`/`doc`.
- Повторяемость: чистая папка `out\stage`, детерминированная сборка .NET, время файлов = время последнего коммита.
- Замер (21.12.2026): сборка ~1.5 мин, установщик 58 МБ, файлы после установки 197 МБ (служба 110, PostgreSQL 77, APK 10).

## Что делает установщик

1. Язык мастера (Русский / Oʻzbekcha / English) → `Signa:DefaultLanguage` (только при первой установке).
2. Останавливает старую службу Signa (обновление) и «осиротевший» PostgreSQL, проверяет порты 7080, 7443, 7432:
   занято — показывает, каким процессом, и не ставит.
3. Файлы → `C:\Program Files\Signa` (папка не выбирается), `appsettings.json` — только если его ещё нет.
4. Служба `Signa`: автозапуск, учётная запись `NT SERVICE\Signa`, перезапуск при сбое (5 с / 15 с / 1 мин).
5. `C:\ProgramData\Signa` — права: SYSTEM, Администраторы, служба.
6. Брандмауэр: `Signa Panel` (7080, только локальная сеть/VPN) и `Signa TSD API` (7443), все профили, только для `Signa.Service.exe`.
7. Запускает службу; ярлык «Signa» в меню «Пуск» → `http://localhost:7080/`.

Удаление («Установка и удаление программ» или `unins000.exe`): служба и правила брандмауэра удаляются, данные в
`C:\ProgramData\Signa` остаются, если в вопросе не выбрано «Да».

## Тихий режим

```powershell
Signa-Setup-0.1.0.exe /VERYSILENT /SUPPRESSMSGBOXES /NORESTART /LANG=uz /LOG=C:\Temp\signa-setup.log
"C:\Program Files\Signa\unins000.exe" /VERYSILENT /SUPPRESSMSGBOXES            # данные остаются
"C:\Program Files\Signa\unins000.exe" /VERYSILENT /SUPPRESSMSGBOXES /DELETEDATA # и данные тоже
```
Код выхода установщика 7 — не прошла подготовка (занят порт, служба не остановилась); причина — в журнале (`/LOG`).

## Проверка

- Полная, от администратора, на машине без Signa: `tools\installer\verify-install.ps1` — занятый порт, установка, служба
  и её учётная запись, PostgreSQL под ней, панель 200, API 7443, APK и QR с сетевым адресом, пользователь переживает
  обновление поверх, остановка гасит PostgreSQL, удаление не оставляет службы и правил. В конце всё удаляет.
- Код проверки портов без прав администратора: собрать обёртку с `#define Privileges "lowest"`, `#include "signa.iss"`
  и своей `InitializeSetup`, которая пишет `CheckPorts` в журнал (так он проверен на этапе 5a).
