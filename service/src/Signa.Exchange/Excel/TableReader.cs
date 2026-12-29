using System.Data.Common;
using System.Globalization;
using System.Text;
using Sylvan.Data.Csv;
using Sylvan.Data.Excel;

namespace Signa.Exchange.Excel;

/// <summary>Файл не удалось прочитать или в нём нет нужных колонок: ключ словаря и подстановки.</summary>
public sealed class ImportFileException(string key, params object?[] args) : Exception(key)
{
    public string Key { get; } = key;
    public object?[] Args { get; } = args;
}

/// <summary>Колонка файла: ключ (скрытая строка-ключ шаблона), ключ словаря с названием, обязательность, доп. синонимы.</summary>
public sealed record ColumnDef(string Key, string TextKey, string[]? Aliases = null);

/// <summary>Раскладка файла (contracts/excel-v1.md): колонки узнаются по имени на любом из трёх языков, порядок не важен.</summary>
public sealed class FileLayout
{
    public static readonly FileLayout Items = new("items",
    [
        new("code", "col.code", ["код товара", "item code", "tovar kodi", "sku"]),
        new("article", "col.article", ["арт", "артикул товара"]),
        new("name", "col.name", ["название", "наименование товара", "номенклатура", "товар", "product", "tovar nomi"]),
        new("variant", "col.variant", ["характеристика товара"]),
        new("package", "col.package", ["упаковка товара", "единица", "ед изм"]),
        new("factor", "col.factor", ["коэф", "кратность", "в упаковке"]),
        new("barcode", "col.barcode", ["штрих код", "шк", "ean", "штрихкоды", "shtrix kod"]),
        new("marking", "col.marking", ["маркировка", "маркируемый", "markirovka"]),
    ], ["name"], ["barcode", "code"]);

    public static readonly FileLayout Tasks = new("tasks",
    [
        new("kind", "col.kind", ["вид операции", "тип"]),
        new("number", "col.number", ["номер документа", "№", "документ", "document", "hujjat raqami"]),
        new("date", "col.date", ["дата документа"]),
        new("warehouse", "col.warehouse", []),
        new("counterparty", "col.counterparty", ["поставщик", "покупатель", "клиент"]),
        new("code", "col.item_code", ["код", "kod", "code", "артикул", "sku"]),
        new("barcode", "col.barcode", ["штрих код", "шк", "ean", "shtrix kod"]),
        new("name", "col.name", ["название", "номенклатура", "товар", "product"]),
        new("package", "col.package", ["единица", "ед изм"]),
        new("plan", "col.plan", ["кол во", "количество план", "учётное", "учетное количество", "остаток", "qty", "plan", "план"]),
        // Необязательная (этап 4): да/нет — показывать ли план на ТСД; пусто — по настройке панели.
        new("show_plan", "col.show_plan", ["показать план", "план на тсд", "show plan on tsd"]),
    ], ["kind", "number"], ["code", "barcode"]);

    private readonly Dictionary<string, string> _byName = new(StringComparer.Ordinal);

    private FileLayout(string kind, ColumnDef[] columns, string[] required, string[]? oneOf)
    {
        Kind = kind;
        Columns = columns;
        Required = required;
        OneOf = oneOf;
        // Ключ и названия на всех языках, затем синонимы: первое совпадение побеждает.
        foreach (var c in columns) _byName.TryAdd(Normalize(c.Key), c.Key);
        foreach (var c in columns)
        foreach (var n in ExchangeText.AllLanguages(c.TextKey))
            _byName.TryAdd(Normalize(n), c.Key);
        foreach (var c in columns)
        foreach (var a in c.Aliases ?? [])
            _byName.TryAdd(Normalize(a), c.Key);
    }

    public string Kind { get; }
    public IReadOnlyList<ColumnDef> Columns { get; }
    public IReadOnlyList<string> Required { get; }
    /// <summary>Достаточно одной из этих колонок (штрихкод или код товара).</summary>
    public IReadOnlyList<string>? OneOf { get; }

    public ColumnDef Column(string key) => Columns.First(c => c.Key == key);

    public string? KeyOf(string? header) => header == null ? null : _byName.GetValueOrDefault(Normalize(header));

    public bool IsComplete(IReadOnlyDictionary<string, int> map) =>
        Required.All(map.ContainsKey) && (OneOf == null || OneOf.Any(map.ContainsKey));

    public string RequiredNames(string lang)
    {
        string Q(string k) => "«" + ExchangeText.Get(Column(k).TextKey, lang) + "»";
        var names = Required.Select(Q).ToList();
        if (OneOf != null) names.Add(string.Join(" / ", OneOf.Select(Q)));
        return string.Join(", ", names);
    }

    /// <summary>Нижний регистр, без пробелов и знаков, ё → е, апострофы узбекского — убраны: «Кол-во», «КОЛ ВО» и «кол.во» равны.</summary>
    public static string Normalize(string s)
    {
        var sb = new StringBuilder(s.Length);
        foreach (var ch in s.Trim().ToLowerInvariant())
        {
            if (ch is '\u02BB' or '\u02BC') continue; // oʻ, tutuq belgisi: «yoʻq» = «yo'q» = «yoq»
            if (char.IsLetterOrDigit(ch)) sb.Append(ch == 'ё' ? 'е' : ch);
            else if (ch == '№') sb.Append(ch);
        }
        return sb.ToString();
    }
}

/// <summary>Строка данных: номер строки в файле (как видит пользователь) и значения по ключам колонок.</summary>
public sealed class MappedRow(int number, string?[] cells, IReadOnlyDictionary<string, int> map)
{
    public int Number { get; } = number;
    public string?[] Cells => cells;

    public string? this[string key] =>
        map.TryGetValue(key, out var i) && i < cells.Length && !string.IsNullOrWhiteSpace(cells[i]) ? cells[i]!.Trim() : null;
}

/// <summary>
/// Потоковое чтение .xlsx (Sylvan.Data.Excel) и .csv (Sylvan.Data.Csv, разделитель определяется сам, UTF-8 или cp1251):
/// строка заголовков ищется в первых 20 строках каждого листа, скрытая строка-ключ шаблона пропускается.
/// Файл в память целиком не загружается.
/// </summary>
public sealed class TableReader : IDisposable
{
    public const int MaxRows = 1_000_000;
    private const int HeaderSearchRows = 20;

    private readonly DbDataReader _reader;
    private readonly ExcelDataReader? _excel;
    private readonly Dictionary<string, int> _map = new();
    private int _rowNumber;

    public IReadOnlyDictionary<string, int> Map => _map;
    public int HeaderRow { get; private set; }
    public IReadOnlyList<string?> HeaderCells { get; private set; } = [];
    /// <summary>Заголовков не было: колонки узнаны по содержимому (ColumnGuess).</summary>
    public bool Guessed { get; private set; }
    private int _skipRows; // строки листа до данных, когда колонки узнаны по содержимому

    static TableReader() => Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);

    private TableReader(DbDataReader reader, ExcelDataReader? excel)
    {
        _reader = reader;
        _excel = excel;
    }

    public static TableReader Open(string path, FileLayout layout, string lang)
    {
        var t = OpenRaw(path);
        try
        {
            t.FindHeader(layout, lang);
            return t;
        }
        catch (ImportFileException e) when (e.Key == "err.no_header" && layout == FileLayout.Items)
        {
            t.Dispose();
            if (Guess(path, lang) is { } guessed) return guessed;
            throw;
        }
        catch
        {
            t.Dispose();
            throw;
        }
    }

    /// <summary>Первый лист, похожий на список товаров. Поток читается только вперёд, поэтому образец и данные — два открытия.</summary>
    private static TableReader? Guess(string path, string lang)
    {
        var sheet = 0;
        (Dictionary<string, int> Map, int HeaderRows)? found = null;
        var skip = 0;
        var width = 0;
        using (var probe = OpenRaw(path))
        {
            do
            {
                var rows = new List<string?[]>();
                var numbers = new List<int>();
                while (rows.Count < ColumnGuess.SampleRows && probe.ReadRaw(out var n, out var cells))
                {
                    if (Array.TrueForAll(cells, string.IsNullOrWhiteSpace)) continue;
                    rows.Add(cells);
                    numbers.Add(n);
                }
                found = ColumnGuess.Items(rows);
                if (found is { } f)
                {
                    skip = numbers[f.HeaderRows] - 1;
                    width = rows.Max(r => r.Length);
                    break;
                }
                sheet++;
            } while (probe._reader.NextResult() && probe.ResetSheet());
        }
        if (found is not { } g) return null;

        var t = OpenRaw(path);
        for (var i = 0; i < sheet; i++)
        {
            t._reader.NextResult();
            t.ResetSheet();
        }
        var names = new string?[width];
        foreach (var kv in g.Map)
        {
            t._map[kv.Key] = kv.Value;
            names[kv.Value] = ExchangeText.Get(FileLayout.Items.Column(kv.Key).TextKey, lang);
        }
        t.HeaderCells = names;
        t.HeaderRow = skip;
        t.Guessed = true;
        t._skipRows = skip;
        return t;
    }

    private static TableReader OpenRaw(string path)
    {
        DbDataReader reader;
        ExcelDataReader? excel = null;
        try
        {
            var ext = Path.GetExtension(path).ToLowerInvariant();
            if (ext is ".csv" or ".txt")
            {
                reader = CsvDataReader.Create(new StreamReader(path, DetectEncoding(path)),
                    new CsvDataReaderOptions { HasHeaders = false, OwnsReader = true });
            }
            else
            {
                excel = ExcelDataReader.Create(path, new ExcelDataReaderOptions
                {
                    Schema = ExcelSchema.NoHeaders,
                    FormulaErrorHandling = FormulaErrorHandling.Null,
                    ReadHiddenRows = true,
                    Culture = CultureInfo.InvariantCulture,
                });
                reader = excel;
            }
        }
        catch (Exception e) when (e is not ImportFileException)
        {
            throw new ImportFileException("err.file", e.Message);
        }

        return new TableReader(reader, excel);
    }

    /// <summary>Excel из 1С и «CSV (разделители — запятые)» в русской Windows часто сохраняют в cp1251.</summary>
    private static Encoding DetectEncoding(string path)
    {
        var buf = new byte[64 * 1024];
        int n;
        using (var f = File.OpenRead(path)) n = f.Read(buf, 0, buf.Length);
        try
        {
            new UTF8Encoding(false, true).GetCharCount(buf, 0, TrimPartialUtf8(buf, n));
            return new UTF8Encoding(false);
        }
        catch (DecoderFallbackException)
        {
            return Encoding.GetEncoding(1251);
        }
    }

    private static int TrimPartialUtf8(byte[] b, int n)
    {
        // Не считать ошибкой многобайтный символ, разрезанный границей буфера.
        var i = n;
        while (i > 0 && n - i < 4 && (b[i - 1] & 0xC0) == 0x80) i--;
        if (i > 0 && (b[i - 1] & 0xC0) == 0xC0) return i - 1;
        return n;
    }

    private void FindHeader(FileLayout layout, string lang)
    {
        do
        {
            for (var i = 0; i < HeaderSearchRows && ReadRaw(out var number, out var cells); i++)
            {
                var map = new Dictionary<string, int>();
                for (var c = 0; c < cells.Length; c++)
                {
                    var key = layout.KeyOf(cells[c]);
                    if (key != null) map.TryAdd(key, c);
                }
                if (layout.IsComplete(map))
                {
                    foreach (var kv in map) _map[kv.Key] = kv.Value;
                    HeaderRow = number;
                    HeaderCells = cells;
                    return;
                }
            }
        } while (_reader.NextResult() && ResetSheet());

        throw new ImportFileException("err.no_header", layout.RequiredNames(lang));
    }

    private bool ResetSheet()
    {
        _rowNumber = 0;
        return true;
    }

    private bool ReadRaw(out int number, out string?[] cells)
    {
        if (!_reader.Read())
        {
            number = 0;
            cells = [];
            return false;
        }
        number = _excel != null ? _excel.RowNumber : ++_rowNumber;
        var n = _excel != null ? _excel.RowFieldCount : _reader.FieldCount;
        cells = new string?[n];
        for (var i = 0; i < n; i++) cells[i] = CellText(i);
        return true;
    }

    private string? CellText(int i)
    {
        if (_excel == null) return _reader.IsDBNull(i) ? null : _reader.GetString(i);
        switch (_excel.GetExcelDataType(i))
        {
            case ExcelDataType.Null or ExcelDataType.Error:
                return null;
            case ExcelDataType.Numeric:
                var d = _excel.GetDouble(i);
                // Штрихкод, сохранённый числом, не должен превратиться в 4.78E+12.
                return Math.Abs(d) < 1e15 && d == Math.Floor(d)
                    ? d.ToString("0", CultureInfo.InvariantCulture)
                    : d.ToString("R", CultureInfo.InvariantCulture);
            case ExcelDataType.DateTime:
                var dt = _excel.GetDateTime(i);
                return dt.TimeOfDay == TimeSpan.Zero
                    ? dt.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture)
                    : dt.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture);
            case ExcelDataType.Boolean:
                return _excel.GetBoolean(i) ? "1" : "0";
            default:
                return _excel.GetString(i);
        }
    }

    /// <summary>Строки данных после заголовка. Пустые строки и строка-ключ шаблона пропускаются.</summary>
    public IEnumerable<MappedRow> Rows(FileLayout layout)
    {
        var first = true;
        var count = 0;
        while (ReadRaw(out var number, out var cells))
        {
            if (number <= _skipRows || Array.TrueForAll(cells, string.IsNullOrWhiteSpace)) continue;
            if (first)
            {
                first = false;
                if (IsKeyRow(cells, layout)) continue;
            }
            if (++count > MaxRows) throw new ImportFileException("err.too_many_rows", MaxRows);
            yield return new MappedRow(number, cells, _map);
        }
    }

    /// <summary>Строка-ключ шаблона (code, name, …): по ней колонки находятся, даже если заголовок переименовали.</summary>
    private bool IsKeyRow(string?[] cells, FileLayout layout)
    {
        var any = false;
        for (var c = 0; c < cells.Length; c++)
        {
            if (string.IsNullOrWhiteSpace(cells[c])) continue;
            var v = cells[c]!.Trim();
            if (!layout.Columns.Any(col => col.Key == v)) return false;
            any = true;
        }
        if (!any) return false;
        for (var c = 0; c < cells.Length; c++)
            if (!string.IsNullOrWhiteSpace(cells[c])) _map[cells[c]!.Trim()] = c;
        return true;
    }

    public void Dispose() => _reader.Dispose();
}
