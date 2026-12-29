using Npgsql;
using Signa.Service.Hosting;
using Signa.Service.Security;

namespace Signa.Service.Api;

/// <summary>
/// API ТСД на порту ApiPort (HTTPS, закреплённый сертификат — ADR-0005). Все методы, кроме pair, подписаны ключом
/// устройства (<see cref="DeviceAuth"/>). Ошибки — <c>{ "error": { code, message_key, args } }</c>.
/// </summary>
public static class ApiEndpoints
{
    private const string DeviceKey = "signa.device";

    public static void Map(IEndpointRouteBuilder routes, string apiHost)
    {
        var api = routes.MapGroup("/api/v1").RequireHost(apiHost);

        api.MapPost("/pair", (HttpContext http, Database db, Pairing pairing, CertificateStore cert) => Run(http, db, async ds =>
        {
            var body = await DeviceAuth.ReadBodyAsync(http);
            var req = ApiJson.Read<PairRequest>(body) ?? throw ApiException.Validation("body");
            return await pairing.PairAsync(ds, req, cert.Sha256, http.Connection.RemoteIpAddress?.ToString(), http.RequestAborted);
        }));

        var signed = api.MapGroup("");
        Signed(signed.MapGet("/sync", (HttpContext http, Database db, string? since, int? limit, string? scope) =>
            Run(http, db, ds => Wrap(SyncApi.ReadAsync(ds, since, limit, scope, http.RequestAborted)))));

        Signed(signed.MapGet("/tasks", (HttpContext http, Database db, string? kind) =>
            Run(http, db, ds => Wrap(TaskApi.ListAsync(ds, kind, http.RequestAborted)))));
        Signed(signed.MapGet("/tasks/{uuid:guid}", (HttpContext http, Database db, Guid uuid, int? version) =>
            Run(http, db, ds => TaskApi.GetAsync(ds, uuid, version, http.RequestAborted))));
        Signed(signed.MapPost("/tasks/{uuid:guid}/take", (HttpContext http, Database db, Guid uuid) =>
            Run(http, db, ds => Wrap(TaskApi.TakeAsync(ds, Dev(http), uuid, ApiJson.Read<TakeRequest>(Dev(http).Body), http.RequestAborted)))));
        Signed(signed.MapPost("/tasks/{uuid:guid}/release", (HttpContext http, Database db, Guid uuid) =>
            Run(http, db, ds => TaskApi.ReleaseAsync(ds, Dev(http), uuid, http.RequestAborted))));
        Signed(signed.MapPost("/tasks/{uuid:guid}/finish", (HttpContext http, Database db, Guid uuid) =>
            Run(http, db, ds => Wrap(TaskApi.FinishAsync(ds, Dev(http), uuid, ApiJson.Read<FinishRequest>(Dev(http).Body), http.RequestAborted)))));
        Signed(signed.MapGet("/tasks/{uuid:guid}/discrepancies", (HttpContext http, Database db, Guid uuid, Guid? user) =>
            Run(http, db, ds => Wrap(Discrepancies.GetAsync(ds, Dev(http), uuid, user, http.RequestAborted)))));
        Signed(signed.MapPost("/collections", (HttpContext http, Database db) =>
            Run(http, db, ds => Wrap(TaskApi.CreateCollectionAsync(ds, Dev(http), ApiJson.Read<CollectionRequest>(Dev(http).Body), http.RequestAborted)))));

        Signed(signed.MapPost("/scans", (HttpContext http, Database db) =>
            Run(http, db, ds => Wrap(ScanIngest.IngestAsync(ds, Dev(http).Id, ApiJson.Read<ScanBatchIn>(Dev(http).Body), http.RequestAborted)))));

        Signed(signed.MapGet("/barcodes/{value}", (HttpContext http, Database db, string value, string? code_type) =>
            Run(http, db, ds => Wrap(DeviceApi.LookupAsync(ds, value, code_type, http.RequestAborted)))));
        Signed(signed.MapPost("/barcodes", (HttpContext http, Database db) =>
            Run(http, db, ds => Wrap(DeviceApi.BindAsync(ds, Dev(http), ApiJson.Read<BindRequest>(Dev(http).Body), http.RequestAborted)))));
        Signed(signed.MapGet("/items", (HttpContext http, Database db, string? q, int? limit) =>
            Run(http, db, ds => Wrap(DeviceApi.SearchAsync(ds, q, limit, http.RequestAborted)))));

        Signed(signed.MapPost("/device/heartbeat", (HttpContext http, Database db) =>
            Run(http, db, ds => Wrap(DeviceApi.HeartbeatAsync(ds, Dev(http), ApiJson.Read<HeartbeatRequest>(Dev(http).Body), http.RequestAborted)))));
        Signed(signed.MapPost("/device/diagnostics", (HttpContext http, Database db) =>
            Run(http, db, ds => DeviceApi.DiagnosticsAsync(ds, Dev(http), ApiJson.Read<DiagRequest>(Dev(http).Body), http.RequestAborted))));
    }

    /// <summary>Обмен с 1С (contracts/onec-api-v1.md) — на том же порту, вход по ключу из панели.</summary>
    public static void MapOneC(IEndpointRouteBuilder routes, string apiHost)
    {
        var g = routes.MapGroup("/api/1c/v1").RequireHost(apiHost);
        // Ключ проверяется до чтения тела.
        Task<IResult> Keyed(HttpContext http, Database db, Func<NpgsqlDataSource, Task<object>> handler) => Run(http, db, async ds =>
        {
            await OneCApi.AuthenticateAsync(http, ds);
            return await handler(ds);
        });
        static async Task<T?> Body<T>(HttpContext http) => ApiJson.Read<T>(await DeviceAuth.ReadBodyAsync(http));

        g.MapPost("/hello", (HttpContext http, Database db) => Keyed(http, db, async ds => await OneCApi.HelloAsync(ds, await Body<OneCHello>(http), http.RequestAborted)));
        g.MapPost("/catalog", (HttpContext http, Database db) => Keyed(http, db, async ds => await OneCApi.CatalogAsync(ds, await Body<OneCCatalog>(http), http.RequestAborted)));
        g.MapPost("/tasks", (HttpContext http, Database db) => Keyed(http, db, async ds => await OneCApi.TasksAsync(ds, await Body<OneCTasks>(http), http.RequestAborted)));
        g.MapGet("/results", (HttpContext http, Database db, int? limit) => Keyed(http, db, ds => OneCApi.ResultsAsync(ds, limit, http.RequestAborted)));
        g.MapGet("/results/{uuid:guid}", (HttpContext http, Database db, Guid uuid) => Keyed(http, db, ds => OneCApi.ResultAsync(ds, uuid, http.RequestAborted)));
        g.MapPost("/results/{uuid:guid}", (HttpContext http, Database db, Guid uuid) => Keyed(http, db, async ds => await OneCApi.AckAsync(ds, uuid, await Body<OneCAck>(http), http.RequestAborted)));
    }

    private static async Task<object> Wrap<T>(Task<T> t) => (await t)!;

    private static DeviceContext Dev(HttpContext http) => (DeviceContext)http.Items[DeviceKey]!;

    /// <summary>Проверка подписи до обработчика: ошибка подписи не доходит до бизнес-логики.</summary>
    private static void Signed(RouteHandlerBuilder b) => b.AddEndpointFilter(async (ctx, next) =>
    {
        var http = ctx.HttpContext;
        var db = http.RequestServices.GetRequiredService<Database>();
        if (db.DataSource is not { } ds) return Error(http, new ApiException(503, "starting", "err.starting"));
        try
        {
            http.Items[DeviceKey] = await http.RequestServices.GetRequiredService<DeviceAuth>().AuthenticateAsync(http, ds);
        }
        catch (ApiException e)
        {
            return Error(http, e);
        }
        return await next(ctx);
    });

    private static async Task<IResult> Run(HttpContext http, Database db, Func<NpgsqlDataSource, Task<object>> handler)
    {
        if (db.DataSource is not { } ds) return Error(http, new ApiException(503, "starting", "err.starting"));
        try
        {
            var result = await handler(ds);
            return Results.Json(result, ApiJson.Options);
        }
        catch (ApiException e)
        {
            return Error(http, e);
        }
        catch (OperationCanceledException) when (http.RequestAborted.IsCancellationRequested)
        {
            return Results.Empty;
        }
        catch (PostgresException e) when (e.SqlState == PostgresErrorCodes.DiskFull)
        {
            return Error(http, new ApiException(507, "disk_full", "err.disk_full"));
        }
        catch (Exception e)
        {
            http.RequestServices.GetRequiredService<ILoggerFactory>().CreateLogger("Signa.Api").LogError(e, "TSD API {Path} failed", http.Request.Path);
            return Error(http, new ApiException(500, "internal", "err.internal"));
        }
    }

    private static IResult Error(HttpContext http, ApiException e) => Results.Json(e.Body, ApiJson.Options, statusCode: e.Status);
}
