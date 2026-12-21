Тестовый пакет службы без установщика (до этапа 5).
Сборка: dotnet publish src/Signa.Service -c Release -r win-x64 --self-contained -p:DebugType=none -o <dir>;
в <dir>/pgsql: из PostgreSQL 16 bin/*.dll + initdb, pg_ctl, postgres, pg_dump (.exe), папки lib и share;
плюс start.cmd и README.txt отсюда; zip через System.IO.Compression (Optimal) — ~86 МБ.

Установщик (этап 5a) заменяет этот пакет: tools/installer/README.md.
