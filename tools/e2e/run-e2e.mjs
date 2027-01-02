// Логика приложения против настоящей службы: поднимает службу с пустой базой на свободных портах, готовит товары, задания
// и кладовщика через панель, как это делает владелец, и запускает ServiceE2eTest. Чужие процессы и данные не трогает.
//   node tools/e2e/run-e2e.mjs [корень репозитория]
// Нужны JAVA_HOME, DOTNET_ROOT, собранная служба (dotnet build) и PostgreSQL: SIGNA_PG_BIN или C:\Projects\_tools\pgsql\bin.
import { spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, readdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { request } from 'node:https';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(process.argv[2] ?? join(dirname(fileURLToPath(import.meta.url)), '..', '..'));
const freePort = () => new Promise(r => { const s = createServer(); s.listen(0, '127.0.0.1', () => { const p = s.address().port; s.close(() => r(p)); }); });
const sleep = ms => new Promise(r => setTimeout(r, ms));
const data = mkdtempSync(join(tmpdir(), 'signa-e2e-'));
const [panel, api, pg] = [await freePort(), await freePort(), await freePort()];
const base = `http://127.0.0.1:${panel}`;
const bin = join(root, 'service', 'src', 'Signa.Service', 'bin', 'Debug', 'net10.0');
const service = spawn(join(process.env.DOTNET_ROOT, 'dotnet.exe'), [join(bin, 'Signa.Service.dll'),
  `--Signa:DataRoot=${data}`, `--Signa:PanelPort=${panel}`, `--Signa:ApiPort=${api}`, `--Signa:Postgres:Port=${pg}`,
  `--Signa:Postgres:BinDir=${process.env.SIGNA_PG_BIN ?? 'C:\\Projects\\_tools\\pgsql\\bin'}`], { stdio: 'ignore' });
const PIN = '4821';
let cookie = '';
const http = (path, body) => fetch(base + path, { method: body ? 'POST' : 'GET', body, redirect: 'manual', headers: cookie ? { cookie } : {} });
const need = (ok, what) => { if (!ok) throw new Error('E2E: ' + what); };
let code = 1;
try {
  let ok = false;
  for (let i = 0; i < 240 && !ok; i++) {
    try { ok = (await (await fetch(base + '/health')).json()).status === 'ok'; } catch { /* ещё не слушает */ }
    if (!ok) await sleep(500);
  }
  need(ok, 'служба не поднялась');

  const set = await http('/password', new URLSearchParams({ password: 'e2e-panel-1' }));
  cookie = (set.headers.get('set-cookie') ?? '').split(';')[0]; // до 0.6.0 пароля нет — 404

  const upload = async (kind, csv) => {
    const f = new FormData();
    f.set('kind', kind);
    f.set('file', new Blob(['\ufeff' + csv]), kind + '.csv');
    const r = await http('/exchange/upload', f);
    const to = new URL(r.headers.get('location') ?? '/', base);
    need(to.searchParams.get('f'), `файл ${kind} не принят`);
    const done = await http('/exchange/commit', new URLSearchParams({ kind, f: to.searchParams.get('f') }));
    need(done.status < 400, `загрузка ${kind}: ${done.status}`);
  };
  const ean = n => { const s = String(478000000000 + n); const sum = [...s].reduce((a, d, i) => a + d * (i % 2 ? 3 : 1), 0); return s + (10 - sum % 10) % 10; };
  const items = [['A1', 'Сок', 'шт', 1], ['A2', 'Чай', 'шт', 2], ['A3', 'Сахар', 'кг', 3]];
  await upload('items', 'Код;Наименование;Штрихкод;Упаковка\n' + items.map(([c, n, u, e]) => `${c};${n};${ean(e)};${u}`).join('\n'));
  const lines = [];
  for (let t = 1; t <= 4; t++) for (const [c, n] of items) lines.push(`Инвентаризация;E2E-${t};${c};${n};10`);
  await upload('tasks', 'Операция;Номер;Код товара;Наименование;Количество\n' + lines.join('\n'));
  await http('/users/save', new URLSearchParams({ name: 'Кладовщик E2E', role: 'picker', lang: 'ru', active: '1', pin: PIN, badge: '' }));

  // «1С»: ключ из панели, товар с коробом × 12 и заказ на 24 штуки.
  const keyPage = await (await http('/settings/onec/key', new URLSearchParams())).text();
  const key = keyPage.match(/signa-[0-9a-f]{48}/)?.[0];
  need(key, 'в панели нет ключа 1С');
  const onec = (path, body) => new Promise((done, fail) => {
    const q = request({ host: '127.0.0.1', port: api, path: '/api/1c/v1/' + path, method: body ? 'POST' : 'GET', rejectUnauthorized: false,
      headers: { authorization: 'Bearer ' + key, 'content-type': 'application/json' } }, r => {
      let t = ''; r.setEncoding('utf8'); r.on('data', x => t += x); r.on('end', () => r.statusCode === 200 ? done(JSON.parse(t)) : fail(new Error(`1С ${path}: ${r.statusCode} ${t}`)));
    });
    q.on('error', fail); q.end(body ? JSON.stringify(body) : undefined);
  });
  const cat = await onec('catalog', { items: [{ ref: 'i-ship', code: 'S1', name: 'Вода', unit: 'шт', packages: [{ ref: 'box', name: 'короб', factor: '12' }],
    barcodes: [{ value: ean(50) }, { value: ean(51), package: 'box' }] }] });
  need(cat.errors.length === 0, 'товар 1С: ' + JSON.stringify(cat.errors));
  const sent = await onec('tasks', { tasks: [{ ref: 'd-ship', kind: 'shipment', number: 'E2E-SHIP', date: '2027-01-02', counterparty: 'E2E Клиент', lines: [{ item: 'i-ship', plan: '24' }] }] });
  need(sent.tasks[0].result === 'created', 'заказ 1С: ' + JSON.stringify(sent));

  const rcpt = await onec('tasks', { tasks: [{ ref: 'd-rcpt', kind: 'receipt', number: 'E2E-RCPT', date: '2027-01-02', counterparty: 'E2E Поставщик', lines: [{ item: 'i-ship', plan: '10' }] }] });
  need(rcpt.tasks[0].result === 'created', 'приёмка 1С: ' + JSON.stringify(rcpt));
  const extra = await onec('catalog', { items: [{ ref: 'i-extra', code: 'S2', name: 'Чай', unit: 'шт', barcodes: [{ value: ean(52) }] }] });
  need(extra.errors.length === 0, 'товар 1С: ' + JSON.stringify(extra.errors));

  const qr = async () => {
    const html = await (await http('/devices/pair', new URLSearchParams())).text();
    const m = html.match(/signa:\/\/pair\?[^"<\s]+/);
    need(m, 'в панели нет QR');
    return m[0].replaceAll('&amp;', '&');
  };
  const env = { ...process.env, SIGNA_E2E_QR: await qr(), SIGNA_E2E_QR_4B: await qr(), SIGNA_E2E_QR_SHIP: await qr(), SIGNA_E2E_SHIPMENT: 'E2E-SHIP', SIGNA_E2E_QR_RCPT: await qr(), SIGNA_E2E_RECEIPT: 'E2E-RCPT', SIGNA_E2E_EXTRA: ean(52), SIGNA_E2E_PANEL: base, SIGNA_E2E_PANEL_COOKIE: cookie, SIGNA_E2E_PIN: PIN };
  const app = join(root, 'app');
  const r = spawnSync(join(process.env.JAVA_HOME, 'bin', 'java.exe'), ['-cp', join(app, 'gradle', 'wrapper', 'gradle-wrapper.jar'), 'org.gradle.wrapper.GradleWrapperMain', '--no-daemon', 'testDebugUnitTest', '--rerun', '--tests', '*ServiceE2eTest*'], { cwd: app, env, encoding: 'utf8', maxBuffer: 1 << 26 });
  const out = join(app, 'build', 'test-results', 'testDebugUnitTest');
  const xml = readFileSync(join(out, readdirSync(out).find(n => n.includes('ServiceE2eTest'))), 'utf8');
  const [, tests, skipped, failures, errors] = xml.match(/tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"/);
  console.log(`E2E: тестов ${tests}, пропущено ${skipped}, упало ${+failures + +errors}`);
  if (r.status === 0) {
    const res = (await onec('results')).results.find(x => x.task === 'd-ship');
    need(res?.comment === 'Нет на полке' && +res.lines[0].fact === 13 && +res.lines[0].plan === 24, 'результат отгрузки в 1С: ' + JSON.stringify(res));
    const got = (await onec('results')).results.find(x => x.task === 'd-rcpt');
    const fact = Object.fromEntries((got?.lines ?? []).map(l => [l.item, `${+l.fact}/${l.plan == null ? '-' : +l.plan}`]));
    need(got?.kind === 'receipt' && fact['i-ship'] === '12/10' && fact['i-extra'] === '1/-', 'результат приёмки в 1С: ' + JSON.stringify(got));
    console.log('E2E: приёмка вернулась в «1С»: принято 12 из 10 и 1 не из документа');
    console.log('E2E: отгрузка вернулась в «1С»: собрано 13 из 24, комментарий на месте');
  }
  // Пропуск здесь — провал: всё нужное скрипт подготовил сам.
  code = r.status === 0 && +tests > 0 && +skipped === 0 ? 0 : 1;
  if (code) console.log((xml.match(/(AssertionError|AssumptionViolated|Exception)[^\n]*/g) ?? []).slice(0, 8).join('\n'), '\n', r.stdout.slice(-1500), r.stderr.slice(-1500));
} catch (e) {
  console.error(e.message);
} finally {
  // Служба убивается, поэтому свой PostgreSQL останавливаем сами, по своей папке данных.
  service.kill();
  spawnSync(join(process.env.SIGNA_PG_BIN ?? 'C:\\Projects\\_tools\\pgsql\\bin', 'pg_ctl.exe'), ['stop', '-D', join(data, 'pgdata'), '-m', 'fast', '-w'], { stdio: 'ignore' });
  await sleep(500);
  try { rmSync(data, { recursive: true, force: true }); } catch { console.log('Осталась временная папка', data); }
}
process.exit(code);
