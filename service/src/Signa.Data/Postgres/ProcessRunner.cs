using System.Diagnostics;
using System.Text;

namespace Signa.Data.Postgres;

internal sealed record ProcessResult(int ExitCode, string Output);

internal static class ProcessRunner
{
    /// <summary>Запуск утилиты с захватом вывода. Только для утилит, которые не оставляют дочерних процессов.</summary>
    public static async Task<ProcessResult> RunAsync(
        string exe, IEnumerable<string> args, IDictionary<string, string>? env, TimeSpan timeout, CancellationToken ct)
    {
        var psi = new ProcessStartInfo(exe)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        // Сообщения утилит — по-английски: их читают в журнале поддержки, а не пользователи.
        psi.Environment["LC_MESSAGES"] = "C";
        psi.Environment["LANG"] = "C";
        if (env != null)
            foreach (var (k, v) in env) psi.Environment[k] = v;

        using var p = Process.Start(psi) ?? throw new InvalidOperationException($"Cannot start {exe}");
        var output = new StringBuilder();
        var lockObj = new object();
        p.OutputDataReceived += (_, e) => { if (e.Data != null) lock (lockObj) output.AppendLine(e.Data); };
        p.ErrorDataReceived += (_, e) => { if (e.Data != null) lock (lockObj) output.AppendLine(e.Data); };
        p.BeginOutputReadLine();
        p.BeginErrorReadLine();

        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeout);
        try
        {
            await p.WaitForExitAsync(cts.Token);
        }
        catch (OperationCanceledException)
        {
            try { p.Kill(entireProcessTree: true); } catch { /* уже завершился */ }
            throw new TimeoutException($"{Path.GetFileName(exe)} did not finish in {timeout.TotalSeconds:0} s");
        }
        p.WaitForExit(); // дочитать буферы вывода
        lock (lockObj) return new ProcessResult(p.ExitCode, output.ToString());
    }

    /// <summary>
    /// Запуск без перенаправления вывода. Нужен для pg_ctl start: postmaster наследует дескрипторы,
    /// и чтение перенаправленного вывода не закончилось бы никогда. Окна и консоли у процесса нет,
    /// поэтому Ctrl+C в консоли разработчика не долетает до PostgreSQL — останавливаем его сами.
    /// </summary>
    public static async Task<int> RunDetachedOutputAsync(
        string exe, IEnumerable<string> args, TimeSpan timeout, CancellationToken ct)
    {
        var psi = new ProcessStartInfo(exe) { UseShellExecute = false, CreateNoWindow = true };
        foreach (var a in args) psi.ArgumentList.Add(a);
        psi.Environment["LC_MESSAGES"] = "C";
        psi.Environment["LANG"] = "C";
        using var p = Process.Start(psi) ?? throw new InvalidOperationException($"Cannot start {exe}");
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeout);
        try
        {
            await p.WaitForExitAsync(cts.Token);
        }
        catch (OperationCanceledException)
        {
            try { p.Kill(); } catch { /* уже завершился */ }
            throw new TimeoutException($"{Path.GetFileName(exe)} did not finish in {timeout.TotalSeconds:0} s");
        }
        return p.ExitCode;
    }
}
