#!/bin/bash
# Забирает новые отчёты ТСД с сервера в .local/reports/ (в git не попадают).
# Адрес (секретный) лежит в .local/reports-url: http://<ip>/signa-rep/<токен>/
set -e
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
URL="$(tr -d ' \r\n' < "$ROOT/.local/reports-url")"
URL="${URL%/up}"; URL="${URL%/}/"
DST="$ROOT/.local/reports"; mkdir -p "$DST"
LIST="$(curl -fsS --max-time 30 -H 'Accept: application/json' "$URL")"
NEW=0
for n in $(printf '%s' "$LIST" | grep -oE '"name":"[^"]+\.txt"' | cut -d'"' -f4); do
  [ -f "$DST/$n" ] && continue
  curl -fsS --max-time 60 -o "$DST/$n.part" "$URL$n" && mv "$DST/$n.part" "$DST/$n" && NEW=$((NEW+1)) && echo "+ $n"
done
echo "Новых отчётов: $NEW, всего: $(ls "$DST" | grep -c '\.txt$')"
