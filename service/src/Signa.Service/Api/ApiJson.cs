using System.Globalization;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Signa.Service.Api;

/// <summary>
/// JSON API ТСД (contracts/tsd-api-v1.md): имена полей snake_case, количества — строкой-десятичным («12.5»), чтобы не
/// терять точность; неизвестные поля игнорируются; пустые (null) поля в ответе не пишутся.
/// </summary>
public static class ApiJson
{
    public static readonly JsonSerializerOptions Options = Create();

    private static JsonSerializerOptions Create()
    {
        var o = new JsonSerializerOptions(JsonSerializerDefaults.Web)
        {
            PropertyNamingPolicy = JsonNamingPolicy.SnakeCaseLower,
            DictionaryKeyPolicy = null,
            DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
            Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
        };
        o.Converters.Add(new DecimalStringConverter());
        o.MakeReadOnly(populateMissingResolver: true);
        return o;
    }

    public static T? Read<T>(byte[] body)
    {
        if (body.Length == 0) return default;
        try
        {
            return JsonSerializer.Deserialize<T>(body, Options);
        }
        catch (JsonException e)
        {
            throw ApiException.Validation("bad_json", e.Path ?? "");
        }
    }

    public static string Write<T>(T value) => JsonSerializer.Serialize(value, Options);

    /// <summary>Количество — строкой («12.5»), без лишних нулей. При чтении принимается и строка, и число.</summary>
    private sealed class DecimalStringConverter : JsonConverter<decimal>
    {
        public override decimal Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
        {
            if (reader.TokenType == JsonTokenType.Number) return reader.GetDecimal();
            if (reader.TokenType == JsonTokenType.String
                && decimal.TryParse(reader.GetString(), NumberStyles.AllowLeadingSign | NumberStyles.AllowDecimalPoint, CultureInfo.InvariantCulture, out var d))
                return d;
            throw new JsonException("decimal expected");
        }

        public override void Write(Utf8JsonWriter writer, decimal value, JsonSerializerOptions options) =>
            writer.WriteStringValue(Format(value));
    }

    public static string Format(decimal value) => value.ToString("0.###", CultureInfo.InvariantCulture);
}

/// <summary>Ошибка API: код из контракта, ключ словаря ТСД и аргументы для текста.</summary>
public sealed class ApiException(int status, string code, string messageKey, IReadOnlyDictionary<string, string>? args = null)
    : Exception(code)
{
    public int Status { get; } = status;
    public string Code { get; } = code;
    public string MessageKey { get; } = messageKey;
    public IReadOnlyDictionary<string, string>? Args { get; } = args;

    public static ApiException Validation(string what, string field = "") =>
        new(400, "validation", "err.validation", new Dictionary<string, string> { ["what"] = what, ["field"] = field });

    public static ApiException NotFound(string what) =>
        new(404, "not_found", "err.not_found", new Dictionary<string, string> { ["what"] = what });

    public object Body => new { error = new ApiError(Code, MessageKey, Args) };
}

public sealed record ApiError(string Code, string MessageKey, IReadOnlyDictionary<string, string>? Args = null);
