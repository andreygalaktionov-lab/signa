using SpreadCheetah;
using SpreadCheetah.Styling;
using SpreadCheetah.Worksheets;

namespace Signa.Exchange.Export;

/// <summary>Колонка листа: заголовок, ширина, текстовый формат (коды и штрихкоды не превращаются в числа), ключ шаблона.</summary>
internal sealed record Col(string Header, double Width = 16, bool Text = false, string? Key = null);

/// <summary>
/// Тонкая обёртка над SpreadCheetah: запись .xlsx потоком прямо в ответ HTTP, строка за строкой, без файла в памяти.
/// Стиль минимальный: жирный заголовок на светлом фоне, закреплённая первая строка, автофильтр.
/// </summary>
internal sealed class Workbook : IAsyncDisposable
{
    private static readonly Style TextStyle = new() { Format = NumberFormat.Standard(StandardNumberFormat.Text) };
    private readonly Spreadsheet _s;
    public StyleId Header { get; }
    public StyleId Text { get; }
    public StyleId Date { get; }
    public StyleId DateTime { get; }
    public StyleId Number { get; }

    private Workbook(Spreadsheet s)
    {
        _s = s;
        Header = s.AddStyle(new Style
        {
            Font = { Bold = true, Color = System.Drawing.Color.FromArgb(0x0D, 0x01, 0x58) },
            Fill = { Color = System.Drawing.Color.FromArgb(0xEA, 0xF3, 0xFC) },
        });
        Text = s.AddStyle(TextStyle);
        Date = s.AddStyle(new Style { Format = NumberFormat.Custom("dd.mm.yyyy") });
        DateTime = s.AddStyle(new Style { Format = NumberFormat.Custom("dd.mm.yyyy hh:mm:ss") });
        Number = s.AddStyle(new Style { Format = NumberFormat.Custom("#,##0.###") });
    }

    public static async Task<Workbook> CreateAsync(Stream output, CancellationToken ct)
    {
        var s = await Spreadsheet.CreateNewAsync(output, new SpreadCheetahOptions { BufferSize = 64 * 1024 }, ct);
        return new Workbook(s);
    }

    /// <summary>Новый лист: заголовок и (для шаблонов и файлов, которые загружают обратно) скрытая строка-ключ.</summary>
    public async Task SheetAsync(string name, IReadOnlyList<Col> cols, bool keyRow, CancellationToken ct)
    {
        var o = new WorksheetOptions { FrozenRows = 1 };
        for (var i = 0; i < cols.Count; i++)
        {
            var co = o.Column(i + 1);
            co.Width = cols[i].Width;
            if (cols[i].Text) co.DefaultStyle = TextStyle;
        }
        o.AutoFilter = new AutoFilterOptions($"A1:{SpreadsheetUtility.GetColumnName(cols.Count)}1");
        await _s.StartWorksheetAsync(SafeName(name), o, ct);
        await _s.AddRowAsync(cols.Select(c => new Cell(c.Header, Header)).ToArray(), ct);
        if (keyRow)
            await _s.AddRowAsync(cols.Select(c => new Cell(c.Key ?? "")).ToArray(), new RowOptions { Hidden = true }, ct);
    }

    public ValueTask RowAsync(Cell[] cells, CancellationToken ct) => _s.AddRowAsync(cells, ct);

    public Cell S(string? v) => new(v);
    public Cell T(string? v) => new(v, Text);
    public Cell N(decimal? v) => v == null ? new Cell((string?)null) : new Cell(v.Value, Number);
    public Cell D(DateOnly? v) => v == null ? new Cell((string?)null) : new Cell(v.Value.ToDateTime(TimeOnly.MinValue), Date);

    /// <summary>Часовой пояс склада (настройка warehouse.timezone): в нём показывается время в ячейках.</summary>
    public TimeZoneInfo Zone { get; set; } = Signa.Data.WarehouseTime.Default;

    /// <summary>Время из базы (UTC) — в поясе склада, без пояса в ячейке.</summary>
    public Cell Dt(DateTime? utc) => utc == null
        ? new Cell((string?)null)
        : new Cell(System.DateTime.SpecifyKind(Signa.Data.WarehouseTime.ToZone(utc.Value, Zone), DateTimeKind.Unspecified), DateTime);

    public ValueTask FinishAsync(CancellationToken ct) => _s.FinishAsync(ct);

    public ValueTask DisposeAsync() => _s.DisposeAsync();

    /// <summary>Имя листа Excel: до 31 знака, без []:*?/\.</summary>
    private static string SafeName(string name)
    {
        var chars = name.Select(ch => "[]:*?/\\".Contains(ch) ? '_' : ch).ToArray();
        var s = new string(chars).Trim();
        return s.Length <= 31 ? s : s[..31];
    }
}
