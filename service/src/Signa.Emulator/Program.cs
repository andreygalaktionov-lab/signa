using System.Text.Json;
using Signa.Emulator;

// Ручная проверка на стенде: dotnet run --project src\Signa.Emulator -- "<текст QR из панели>" [сканов]
// Подключается по QR, синхронизируется, берёт первое задание инвентаризации, отправляет сканы его штрихкодов,
// повторяет ту же пачку (проверка идемпотентности), шлёт heartbeat. Текст QR — под картинкой в панели не показывается;
// его можно получить, отсканировав QR телефоном, или из журнала службы.
if (args.Length < 1)
{
    Console.WriteLine("usage: Signa.Emulator \"signa://pair?v=1&h=host:7443&c=CODE&fp=SHA256\" [scans=20]");
    return 2;
}
var scans = args.Length > 1 ? int.Parse(args[1], System.Globalization.CultureInfo.InvariantCulture) : 20;
using var emu = new TsdEmulator(args[0]);
var pair = await emu.PairAsync();
Console.WriteLine($"pair: {pair.Status} {pair.Json}");
if (!pair.Ok) return 1;
var pages = await emu.SyncAsync();
Console.WriteLine($"sync: {pages.Count} page(s), cursor {emu.BaseCursor}");
var list = await emu.GetAsync("/api/v1/tasks?kind=inventory");
var first = list.Json.EnumerateArray().FirstOrDefault();
if (first.ValueKind != JsonValueKind.Object)
{
    Console.WriteLine("no inventory tasks — load Задания.xlsx in the panel");
    return 0;
}
var task = Guid.Parse(first.GetProperty("uuid").GetString()!);
var take = await emu.TakeAsync(task);
Console.WriteLine($"take {first.GetProperty("number")}: {take.Status}, lines {take.Json.GetProperty("lines").GetArrayLength()}");
var codes = take.Json.GetProperty("barcodes").EnumerateArray().Select(b => b.GetProperty("value").GetString()!).ToList();
if (codes.Count == 0) codes.Add("4780000005019");
for (var i = 0; i < scans; i++) emu.Scan(task, codes[i % codes.Count]);
var sw = System.Diagnostics.Stopwatch.StartNew();
var replies = await emu.FlushAsync(resend: true);
Console.WriteLine($"scans: {scans} in {replies.Count} batch(es), sent twice, {sw.ElapsedMilliseconds} ms; last reply {replies[^1].Json}");
Console.WriteLine($"heartbeat: {(await emu.HeartbeatAsync()).Json}");
Console.WriteLine($"release: {(await emu.ReleaseAsync(task)).Json}");
return 0;
