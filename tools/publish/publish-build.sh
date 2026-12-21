#!/bin/bash
# Выкладывает APK в ветку builds (только последняя сборка, история не копится).
# Использование: tools/publish/publish-build.sh <путь к apk> "<подпись версии>" [доп. файлы для страницы...]
# На сервере раздачи после этого: ~/signa-dl-sync.sh
set -e
APK="$1"; LABEL="${2:-сборка}"
[ -f "$APK" ] || { echo "Нет файла $APK"; exit 1; }
HERE="$(cd "$(dirname "$0")" && pwd)"
REMOTE="$(git -C "$HERE" remote get-url origin)"
STAMP=$(date +%Y%m%d-%H%M)
NAME="signa-$STAMP.apk"
W="$(mktemp -d)"
cp "$APK" "$W/$NAME"
cp "$HERE/vendor/qrcode.js" "$W/"
EXTRA=""
for f in "${@:3}"; do if [ -d "$f" ]; then cp -r "$f" "$W/"; else cp "$f" "$W/"; b=$(basename "$f"); EXTRA="$EXTRA<p><a href=\"$b\">$b</a></p>"; fi; done
SHA=$(sha256sum "$W/$NAME" | cut -d' ' -f1)
SIZE=$(du -h "$W/$NAME" | cut -f1)
sed -e "s#__APK__#$NAME#g" -e "s#__LABEL__#$LABEL#g" -e "s#__DATE__#$(date '+%d.%m.%Y %H:%M')#g" \
    -e "s#__SHA__#$SHA#g" -e "s#__SIZE__#$SIZE#g" -e "s#__EXTRA__#$EXTRA#g" "$HERE/index.template.html" > "$W/index.html"
echo "$LABEL ($STAMP)" > "$W/version.txt"
echo "$SHA  $NAME" > "$W/sha256.txt"
cd "$W"
git init -q -b builds
git -c user.name="Claude Code" -c user.email="noreply@anthropic.com" add -A
git -c user.name="Claude Code" -c user.email="noreply@anthropic.com" commit -q -m "Сборка $LABEL ($STAMP)"
GIT_SSH_COMMAND="ssh -o BatchMode=yes" git push -q -f "$REMOTE" builds:builds
cd - >/dev/null; rm -rf "$W"
echo "Выложено: $NAME ($SIZE), SHA-256 $SHA"
