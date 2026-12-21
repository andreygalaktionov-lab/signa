using Npgsql;

namespace Signa.Exchange.Import;

/// <summary>
/// Команды загрузки. Один set-based запрос на 100 000 строк идёт секунды, на слабом сервере клиента под нагрузкой —
/// дольше стандартных 30 с Npgsql; обрыв по таймауту откатил бы всю загрузку. Поэтому у команд загрузки свой предел.
/// </summary>
internal static class ImportSql
{
    public const int TimeoutSeconds = 600;

    public static NpgsqlCommand Command(string sql, NpgsqlConnection c) => new(sql, c) { CommandTimeout = TimeoutSeconds };
}
