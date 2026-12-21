#!/usr/bin/env python3
"""Приёмник отчётов Signa с ТСД (только для разработки и пилота).

Слушает 127.0.0.1:8790, снаружи доступен только через Caddy по секретному пути
/signa-rep/<токен>/up. Каждый POST сохраняется отдельным .txt в REPORT_DIR.
Только стандартная библиотека Python 3.
"""
import gzip
import os
import re
import secrets
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REPORT_DIR = os.environ.get("SIGNA_REPORT_DIR", "/srv/signa-reports")
PORT = int(os.environ.get("SIGNA_REPORT_PORT", "8790"))
MAX_BODY = 5 * 1024 * 1024          # сжатое тело
MAX_TEXT = 20 * 1024 * 1024         # после распаковки
KEEP_FILES = 2000                   # старые удаляются
SAFE = re.compile(r"[^A-Za-z0-9._-]+")


def clean(value, default, limit=40):
    value = SAFE.sub("-", (value or "").strip())[:limit].strip("-.")
    return value or default


def prune():
    names = sorted(n for n in os.listdir(REPORT_DIR) if n.endswith(".txt"))
    for n in names[:-KEEP_FILES] if len(names) > KEEP_FILES else []:
        try:
            os.remove(os.path.join(REPORT_DIR, n))
        except OSError:
            pass


class Handler(BaseHTTPRequestHandler):
    server_version = "signa-rep/1"

    def reply(self, code, text):
        body = (text + "\n").encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        self.reply(200, "signa-rep ok")

    def do_POST(self):
        try:
            length = int(self.headers.get("Content-Length") or "0")
        except ValueError:
            return self.reply(400, "bad length")
        if length <= 0:
            return self.reply(400, "empty")
        if length > MAX_BODY:
            return self.reply(413, "too large")
        data = self.rfile.read(length)
        if (self.headers.get("Content-Encoding") or "").lower() == "gzip":
            try:
                data = gzip.decompress(data)
            except Exception:
                return self.reply(400, "bad gzip")
        if len(data) > MAX_TEXT:
            return self.reply(413, "too large")
        text = data.decode("utf-8", errors="replace")
        device = clean(self.headers.get("X-Signa-Device"), "device")
        kind = clean(self.headers.get("X-Signa-Kind"), "report", 12)
        app = clean(self.headers.get("X-Signa-App"), "?", 20)
        name = "%s-%s-%s-%s.txt" % (time.strftime("%Y%m%d-%H%M%S"), device, kind, secrets.token_hex(3))
        head = "# signa-rep %s kind=%s device=%s app=%s from=%s\n" % (
            time.strftime("%Y-%m-%d %H:%M:%S %z"), kind, device, app,
            self.headers.get("X-Forwarded-For") or self.client_address[0])
        tmp = os.path.join(REPORT_DIR, "." + name)
        with open(tmp, "w", encoding="utf-8", newline="") as f:
            f.write(head)
            f.write(text)
        os.chmod(tmp, 0o644)
        os.replace(tmp, os.path.join(REPORT_DIR, name))
        prune()
        self.reply(200, "ok " + name)

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.address_string(), fmt % args))


if __name__ == "__main__":
    os.makedirs(REPORT_DIR, exist_ok=True)
    ThreadingHTTPServer.daemon_threads = True
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
