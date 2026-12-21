namespace Signa.Service;

/// <summary>Секция "Signa" файла appsettings.json рядом со службой — единственное место настроек службы.</summary>
public sealed class SignaOptions
{
    /// <summary>Корень данных: кластер PostgreSQL, журналы, сертификат, бэкапы. Пусто = %ProgramData%\Signa.</summary>
    public string DataRoot { get; set; } = "";

    /// <summary>Порт веб-панели (HTTP, только локальная сеть — ADR-0005 п. 4).</summary>
    public int PanelPort { get; set; } = 7080;

    /// <summary>Порт API ТСД (HTTPS с самоподписанным сертификатом — ADR-0005 п. 1). Только его можно открывать в интернет.</summary>
    public int ApiPort { get; set; } = 7443;

    /// <summary>Язык панели по умолчанию; выбирается в установщике (ADR-0003).</summary>
    public string DefaultLanguage { get; set; } = "ru";

    public PostgresSection Postgres { get; set; } = new();

    public sealed class PostgresSection
    {
        /// <summary>Папка с бинарниками PostgreSQL; относительный путь — от папки службы.</summary>
        public string BinDir { get; set; } = "pgsql\\bin";

        public int Port { get; set; } = 7432;
    }

    public string ResolvedDataRoot => string.IsNullOrWhiteSpace(DataRoot)
        ? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "Signa")
        : Path.GetFullPath(Environment.ExpandEnvironmentVariables(DataRoot));

    public string ResolvedBinDir => Path.GetFullPath(Environment.ExpandEnvironmentVariables(Postgres.BinDir), AppContext.BaseDirectory);

    public string PgDataDir => Path.Combine(ResolvedDataRoot, "pgdata");
    public string LogDir => Path.Combine(ResolvedDataRoot, "logs");
    public string BackupDir => Path.Combine(ResolvedDataRoot, "backups");
    public string SecretsDir => Path.Combine(ResolvedDataRoot, "secrets");
    /// <summary>Загруженные файлы Excel (предпросмотр, «файл с пометками»); хранятся 30 дней.</summary>
    public string InboxDir => Path.Combine(ResolvedDataRoot, "inbox");
}
