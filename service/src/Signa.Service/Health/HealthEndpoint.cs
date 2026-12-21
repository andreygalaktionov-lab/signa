using System.Reflection;
using Dapper;
using Signa.Service.Hosting;
using Signa.Service.Security;

namespace Signa.Service.Health;

public sealed record HealthReport(
    string Status, string Version, HealthDb Db, HealthDisk Disk, HealthQueues Queues, HealthTls Tls);
public sealed record HealthDb(string State, bool Reachable, int? SchemaVersion, int ExpectedSchemaVersion, string? Error);
public sealed record HealthDisk(long FreeBytes, bool Ok);
public sealed record HealthQueues(long? OutboxPending);
public sealed record HealthTls(string CertSha256);

public sealed class HealthService(Database database, SignaOptions options, CertificateStore cert)
{
    /// <summary>Меньше этого свободного места — тревога: сканы и бэкапы не должны упереться в диск (сценарий 9).</summary>
    public const long MinFreeBytes = 1L << 30;

    public static readonly string Version =
        typeof(HealthService).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion.Split('+')[0]
        ?? "0.0.0";

    public async Task<HealthReport> CheckAsync(CancellationToken ct)
    {
        var disk = CheckDisk();
        int? schema = null;
        long? outbox = null;
        var reachable = false;
        var error = database.Error;
        var ds = database.DataSource;
        if (ds != null)
        {
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(TimeSpan.FromSeconds(3));
                await using var c = await ds.OpenConnectionAsync(cts.Token);
                // Один запрос на проверку: число запросов не зависит от объёма данных.
                var row = await c.QuerySingleAsync<(int Schema, long Outbox)>(new CommandDefinition(
                    """
                    select (select coalesce(max(version), 0) from schema_migration),
                           (select count(*) from outbox where state = 'pending')
                    """, cancellationToken: cts.Token));
                schema = row.Schema;
                outbox = row.Outbox;
                reachable = true;
            }
            catch (Exception e) when (e is not OperationCanceledException || !ct.IsCancellationRequested)
            {
                error = e.Message;
            }
        }

        var state = database.Stage switch
        {
            DatabaseStage.Starting => "starting",
            DatabaseStage.Failed => "failed",
            _ => reachable ? "ready" : "unreachable",
        };
        var ok = reachable && schema == database.TargetSchemaVersion && disk.Ok;
        var status = ok ? "ok" : database.Stage == DatabaseStage.Starting ? "starting" : "fail";
        return new HealthReport(status, Version,
            new HealthDb(state, reachable, schema, database.TargetSchemaVersion, error),
            disk, new HealthQueues(outbox), new HealthTls(cert.Sha256));
    }

    private HealthDisk CheckDisk()
    {
        try
        {
            var free = new DriveInfo(Path.GetPathRoot(options.ResolvedDataRoot)!).AvailableFreeSpace;
            return new HealthDisk(free, free >= MinFreeBytes);
        }
        catch (Exception)
        {
            return new HealthDisk(-1, false);
        }
    }

    public static void Map(IEndpointRouteBuilder app)
    {
        app.MapGet("/health", async (HealthService health, HttpContext http) =>
        {
            var r = await health.CheckAsync(http.RequestAborted);
            http.Response.Headers.CacheControl = "no-store";
            return Results.Json(r, HealthJson.Default.HealthReport, statusCode: r.Status == "ok" ? 200 : 503);
        });
    }
}

[System.Text.Json.Serialization.JsonSourceGenerationOptions(
    PropertyNamingPolicy = System.Text.Json.Serialization.JsonKnownNamingPolicy.SnakeCaseLower)]
[System.Text.Json.Serialization.JsonSerializable(typeof(HealthReport))]
public sealed partial class HealthJson : System.Text.Json.Serialization.JsonSerializerContext;
