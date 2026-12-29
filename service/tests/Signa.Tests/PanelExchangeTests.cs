using System.Net;
using System.Net.Http.Headers;
using System.Text.Json;
using Npgsql;
using Signa.Service;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Панель целиком: загрузка Excel с предпросмотром, применение, шаблоны, выгрузки, защита формы, три языка.</summary>
[Collection(ServiceCollection.Name)]
public sealed class PanelExchangeTests : IDisposable
{
    private readonly string _root = TestPaths.NewTempDir("pnl");
    private readonly int _panelPort = TestPaths.FreePort();

    public void Dispose()
    {
        NpgsqlConnection.ClearAllPools();
        TestPaths.TryDelete(_root);
    }

    private string Url(string path) => $"http://127.0.0.1:{_panelPort}{path}";

    [Fact]
    public async Task Upload_preview_commit_and_downloads()
    {
        var app = SignaApp.Build(
        [
            $"--Signa:DataRoot={_root}", $"--Signa:PanelPort={_panelPort}", $"--Signa:ApiPort={TestPaths.FreePort()}",
            $"--Signa:Postgres:Port={TestPaths.FreePort()}", $"--Signa:Postgres:BinDir={PgBinaries.Locate()}", "--Signa:DefaultLanguage=ru",
        ]);
        await app.StartAsync();
        using var http = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false, UseCookies = false }) { Timeout = TimeSpan.FromSeconds(60) };
        try
        {
            var deadline = DateTime.UtcNow.AddSeconds(90);
            while (JsonDocument.Parse(await (await http.GetAsync(Url("/health"))).Content.ReadAsStringAsync()).RootElement.GetProperty("status").GetString() != "ok")
            {
                Assert.True(DateTime.UtcNow < deadline, "service did not start");
                await Task.Delay(250);
            }

            await PanelLogin.SetPasswordAsync(http, Url(""));
            var page = await http.GetStringAsync(Url("/exchange"));
            Assert.Contains("Задания инвентаризации", page);
            Assert.Contains("/exchange/template/items?file_lang=uz", page);
            Assert.Contains("Tovarlar", await http.GetStringAsync(Url("/exchange?lang=uz")));
            Assert.Contains("Inventory tasks", await http.GetStringAsync(Url("/exchange?lang=en")));
            Assert.Contains("Заданий пока нет", await http.GetStringAsync(Url("/tasks")));

            var template = await http.GetAsync(Url("/exchange/template/tasks?file_lang=en"));
            Assert.Equal(HttpStatusCode.OK, template.StatusCode);
            Assert.Equal("Tasks.xlsx", template.Content.Headers.ContentDisposition!.FileNameStar);
            Assert.Equal("Tasks", Xlsx.Read(await template.Content.ReadAsByteArrayAsync()).Keys.Single());

            var font = await http.GetAsync(Url("/fonts/manrope-latin.woff2"));
            Assert.Equal("font/woff2", font.Content.Headers.ContentType!.MediaType);
            Assert.Contains("Manrope", await http.GetStringAsync(Url("/panel.css")));

            // Загрузка → 303 на предпросмотр.
            var dir = TestPaths.NewTempDir("pnlx");
            var items = await Xlsx.WriteAsync(dir, "Товары.xlsx",
                [["Код", "Наименование", "Штрихкод"], ["A", "Сок", "4780000005019"], ["B", "Чай", "https://x.uz"]]);
            var tasks = await Xlsx.WriteAsync(dir, "Задания.xlsx",
                [["Операция", "Номер", "Код товара", "Количество"], ["Инвентаризация", "ИНВ-1", "A", "3"]]);

            var preview = await UploadAsync(http, "items", items);
            Assert.Contains("Строк в файле: 2", preview);
            Assert.Contains("Новых товаров", preview);
            Assert.Contains("это ссылка, а не штрихкод", preview);
            Assert.Contains("/exchange/marked?", preview);
            var sha = Between(preview, "name=\"f\" value=\"", "\"");

            var marked = await http.GetAsync(Url($"/exchange/marked?kind=items&f={sha}"));
            Assert.Equal(HttpStatusCode.OK, marked.StatusCode);
            Assert.Contains(Xlsx.Read(await marked.Content.ReadAsByteArrayAsync())["Товары"], r => r[0]?.Contains("ссылка") == true);

            // Форма с чужой страницы — отказ.
            var foreign = new HttpRequestMessage(HttpMethod.Post, Url("/exchange/commit"))
            {
                Content = new FormUrlEncodedContent(new Dictionary<string, string> { ["kind"] = "items", ["f"] = sha }),
            };
            foreign.Headers.Add("Origin", "http://evil.example");
            Assert.Equal(HttpStatusCode.Forbidden, (await http.SendAsync(foreign)).StatusCode);

            var done = await CommitAsync(http, "items", sha);
            Assert.Contains("Файл загружен.", done);
            var again = await CommitAsync(http, "items", sha);
            Assert.Contains("уже загружен", again);

            var tPreview = await UploadAsync(http, "tasks", tasks);
            await CommitAsync(http, "tasks", Between(tPreview, "name=\"f\" value=\"", "\""));
            var exchange = await http.GetStringAsync(Url("/exchange"));
            Assert.Contains("Последние загрузки", exchange);
            Assert.Contains("Товары.xlsx", exchange);

            var list = await http.GetStringAsync(Url("/tasks"));
            Assert.Contains("ИНВ-1", list);
            var id = Between(list, "href=\"/tasks/", "\"");
            var result = await http.GetAsync(Url($"/tasks/{id}/result"));
            Assert.Equal(HttpStatusCode.OK, result.StatusCode);
            Assert.StartsWith("Результат_ИНВ-1_", result.Content.Headers.ContentDisposition!.FileNameStar);
            Assert.Equal("Итог", Xlsx.Read(await result.Content.ReadAsByteArrayAsync()).Keys.First());
            Assert.Contains(TimeZoneInfo.ConvertTime(DateTimeOffset.UtcNow, Signa.Data.WarehouseTime.Default).ToString("dd.MM.yyyy"), await http.GetStringAsync(Url("/tasks"))); // отметка «выгружено» — дата в поясе склада, не машины

            var barcodes = await http.GetAsync(Url("/exchange/barcodes?lang=uz"));
            Assert.Equal(["Shtrixkodlar", "Tovarsiz"], Xlsx.Read(await barcodes.Content.ReadAsByteArrayAsync()).Keys);

            // Язык в переключателе не теряет открытый файл.
            var uzPreview = await http.GetStringAsync(Url($"/exchange/preview?kind=items&f={sha}&lang=uz"));
            Assert.Contains($"f={sha}&amp;lang=ru", uzPreview);
            Assert.Contains("Qayta yuklash hech narsani", uzPreview);
            TestPaths.TryDelete(dir);
        }
        finally
        {
            await app.StopAsync();
            await app.DisposeAsync();
        }
    }

    private async Task<string> UploadAsync(HttpClient http, string kind, string path)
    {
        using var form = new MultipartFormDataContent();
        form.Add(new StringContent(kind), "kind");
        var file = new ByteArrayContent(await File.ReadAllBytesAsync(path));
        file.Headers.ContentType = new MediaTypeHeaderValue("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        form.Add(file, "file", Path.GetFileName(path));
        var req = new HttpRequestMessage(HttpMethod.Post, Url("/exchange/upload")) { Content = form };
        req.Headers.Add("Origin", $"http://127.0.0.1:{_panelPort}");
        var resp = await http.SendAsync(req);
        Assert.Equal(HttpStatusCode.Redirect, resp.StatusCode);
        var location = resp.Headers.Location!.ToString();
        Assert.StartsWith($"/exchange/preview?kind={kind}&f=", location);
        return await http.GetStringAsync(Url(location));
    }

    private async Task<string> CommitAsync(HttpClient http, string kind, string sha)
    {
        var req = new HttpRequestMessage(HttpMethod.Post, Url("/exchange/commit"))
        {
            Content = new FormUrlEncodedContent(new Dictionary<string, string> { ["kind"] = kind, ["f"] = sha }),
        };
        req.Headers.Add("Referer", Url("/exchange/preview"));
        var resp = await http.SendAsync(req);
        Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
        return await resp.Content.ReadAsStringAsync();
    }

    private static string Between(string s, string start, string end)
    {
        var i = s.IndexOf(start, StringComparison.Ordinal);
        Assert.True(i >= 0, $"'{start}' not found");
        i += start.Length;
        return s[i..s.IndexOf(end, i, StringComparison.Ordinal)];
    }
}
