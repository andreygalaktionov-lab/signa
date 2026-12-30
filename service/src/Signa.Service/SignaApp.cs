using Microsoft.AspNetCore.ResponseCompression;
using Serilog;
using Signa.Data.Migrations;
using Signa.Service.Api;
using Signa.Data.Postgres;
using Signa.Service.Health;
using Signa.Service.Hosting;
using Signa.Service.Panel;
using Signa.Service.Security;

namespace Signa.Service;

public static class SignaApp
{
    public const string ServiceName = "Signa";

    /// <summary>Собирает приложение. Одинаково для службы Windows, консоли разработчика и тестов.</summary>
    public static WebApplication Build(string[] args)
    {
        var builder = WebApplication.CreateBuilder(new WebApplicationOptions
        {
            Args = args,
            // Служба Windows стартует в System32: настройки и ресурсы — из папки службы.
            ContentRootPath = AppContext.BaseDirectory,
        });
        builder.Host.UseWindowsService(o => o.ServiceName = ServiceName);
        builder.Services.Configure<HostOptions>(o => o.ShutdownTimeout = TimeSpan.FromSeconds(60));

        var options = builder.Configuration.GetSection("Signa").Get<SignaOptions>() ?? new SignaOptions();
        builder.Services.AddSingleton(options);

        Directory.CreateDirectory(options.LogDir);
        builder.Services.AddSerilog((_, lc) => lc
            .ReadFrom.Configuration(builder.Configuration)
            .Enrich.FromLogContext()
            .WriteTo.Console(formatProvider: System.Globalization.CultureInfo.InvariantCulture)
            .WriteTo.File(Path.Combine(options.LogDir, "signa-.log"),
                rollingInterval: RollingInterval.Day,
                retainedFileCountLimit: 30,
                fileSizeLimitBytes: 50L * 1024 * 1024,
                rollOnFileSizeLimit: true,
                shared: true,
                formatProvider: System.Globalization.CultureInfo.InvariantCulture,
                outputTemplate: "{Timestamp:yyyy-MM-dd HH:mm:ss.fff zzz} [{Level:u3}] {SourceContext}: {Message:lj}{NewLine}{Exception}"));

        // Сертификат нужен Kestrel до старта, поэтому создаётся здесь, синхронно (ECDSA — миллисекунды).
        SecretsDirectory.Ensure(options.SecretsDir);
        var cert = CertificateStore.LoadOrCreate(options.SecretsDir);
        builder.Services.AddSingleton(cert);

        builder.WebHost.ConfigureKestrel(k =>
        {
            k.AddServerHeader = false;
            k.ListenAnyIP(options.PanelPort);
            k.ListenAnyIP(options.ApiPort, l => l.UseHttps(cert.Certificate));
        });

        builder.Services.AddSingleton(sp => new EmbeddedPostgres(new PostgresOptions
        {
            BinDir = options.ResolvedBinDir,
            DataDir = options.PgDataDir,
            PasswordFile = Path.Combine(options.SecretsDir, "pg.pwd"),
            Port = options.Postgres.Port,
        }, sp.GetRequiredService<ILogger<EmbeddedPostgres>>()));
        builder.Services.AddSingleton<IMigrationSource, EmbeddedMigrationSource>();
        builder.Services.AddSingleton<Database>();
        builder.Services.AddSingleton<HealthService>();
        builder.Services.AddHostedService<DatabaseBootstrapper>();
        builder.Services.AddSingleton<DeviceAuth>();
        builder.Services.AddSingleton<Pairing>();
        var password = new PanelPassword(options.SecretsDir);
        builder.Services.AddSingleton(password);
        builder.Services.AddSingleton<Backups>();
        builder.Services.AddHostedService<BackupSchedule>();

        // ТСД в мобильном интернете: справочник сжимается в несколько раз. Панель не сжимаем — она в локальной сети.
        builder.Services.AddResponseCompression(c => { c.EnableForHttps = true; c.Providers.Add<GzipCompressionProvider>(); });

        var app = builder.Build();
        app.Use(async (http, next) =>
        {
            http.Response.Headers.XContentTypeOptions = "nosniff";
            http.Response.Headers["Referrer-Policy"] = "no-referrer";
            http.Response.Headers.ContentSecurityPolicy = "default-src 'self'; frame-ancestors 'none'";
            await PanelEndpoints.LanOnly(http, () => AuthPages.Require(http, next, options.PanelPort, password), options.PanelPort, options);
        });

        // Порт API может быть открыт в интернет — ради ТСД. Обмен с 1С и состояние службы — только своей сети и VPN.
        app.Use(async (http, next) =>
        {
            if (http.Connection.LocalPort == options.ApiPort && !NetworkFilter.ApiAllowed(http.Request.Path, http.Connection.RemoteIpAddress))
            {
                http.Response.StatusCode = StatusCodes.Status403Forbidden;
                return;
            }
            await next();
        });
        app.UseWhen(http => http.Connection.LocalPort == options.ApiPort, b => b.UseResponseCompression());

        // /health — на обоих портах: панель показывает состояние, ТСД проверяет связь.
        HealthService.Map(app);
        PanelEndpoints.Map(app, $"*:{options.PanelPort}");
        ApiEndpoints.Map(app, $"*:{options.ApiPort}");
        ApiEndpoints.MapOneC(app, $"*:{options.ApiPort}");

        app.Lifetime.ApplicationStarted.Register(() => app.Logger.LogInformation(
            "Signa {Version} started: panel http://localhost:{PanelPort}/, TSD API https://*:{ApiPort}/, data {DataRoot}",
            HealthService.Version, options.PanelPort, options.ApiPort, options.ResolvedDataRoot));
        app.Lifetime.ApplicationStarted.Register(() => app.Logger.LogInformation(
            "TLS certificate SHA-256: {Fingerprint}", cert.Sha256));
        return app;
    }
}
