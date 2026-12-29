using System.Net;
using Microsoft.Extensions.DependencyInjection;
using Signa.Data.Sync;
using Signa.Service.Hosting;
using Signa.Tests.Infrastructure;

namespace Signa.Tests;

/// <summary>Резервные копии и восстановление (ADR-0011) на живой службе, в том числе перенос на другой компьютер.</summary>
[Collection(Infrastructure.ServiceCollection.Name)]
public sealed class BackupTests(ApiFixture f) : IClassFixture<ApiFixture>
{
    private Backups B => f.App.Services.GetRequiredService<Backups>();

    private static FormUrlEncodedContent Form(params (string, string)[] f) => new(f.Select(x => KeyValuePair.Create(x.Item1, x.Item2)));

    /// <summary>Служба сама делает первую копию при запуске — дождаться, чтобы она не мешала.</summary>
    private async Task<Backups> ReadyAsync()
    {
        for (var i = 0; i < 100 && B.Last == null; i++) await Task.Delay(200);
        Assert.NotNull(B.Last);
        for (var i = 0; ; i++)
        {
            try { await B.CreateAsync(default); return B; }
            catch (BackupException e) when (e.Key == "bak.busy" && i < 50) { await Task.Delay(100); }
        }
    }

    [Theory]
    [InlineData(null, true)]
    [InlineData(-1.0, false)]
    [InlineData(-23.9, false)]
    [InlineData(-24.0, true)]
    [InlineData(-240.0, true)]
    [InlineData(48.0, true)] // часы компьютера перевели назад
    public void Copy_is_due_once_a_day(double? hours, bool due)
    {
        var now = new DateTime(2026, 12, 29, 9, 0, 0, DateTimeKind.Utc);
        Assert.Equal(due, Backups.IsDue(hours is { } h ? now.AddHours(h) : null, now));
    }

    [Fact]
    public async Task Restore_brings_back_data_and_paired_tsd_works_on()
    {
        var b = await ReadyAsync();
        var s = await f.SeedAsync();
        using var emu = await f.PairedAsync();
        emu.Scan(s.Task, s.EanA);
        await emu.FlushAsync();
        await emu.SyncAsync("catalog");
        var copy = await b.CreateAsync(default);

        // После копии: задание и товар испорчены, появился лишний товар.
        await f.ScalarAsync<object>("update item set name = 'ИСПОРЧЕНО' where id = @id", new { id = s.ItemA });
        await f.ScalarAsync<object>("update task_line set fact = 999 where id = @id", new { id = s.LineA });
        await f.ScalarAsync<object>("insert into item (code, name) values ('LATE', 'Позже')");

        var page = await f.Panel.PostAsync(f.PanelUrl("/backups/restore"), Form(("name", copy)));
        Assert.Contains("Поставьте галочку", await page.Content.ReadAsStringAsync());
        var done = await f.Panel.PostAsync(f.PanelUrl("/backups/restore"), Form(("name", copy), ("sure", "1")));
        Assert.Equal("/backups?ok=restored", done.Headers.Location?.OriginalString);

        Assert.StartsWith("Сок", await f.ScalarAsync<string>("select name from item where id = @id", new { id = s.ItemA }));
        Assert.Equal(1, await f.FactAsync(s.LineA));
        Assert.Equal(0, await f.ScalarAsync<long>("select count(*) from item where code = 'LATE'"));
        Assert.Equal(1, await f.ScalarAsync<long>("select count(*) from pg_database where datname like 'signa%'")); // временных баз не осталось

        // Подключённый ТСД работает дальше и получает справочник заново.
        var again = await emu.SyncAsync("catalog");
        Assert.Contains(again, p => p.GetProperty("items").EnumerateArray().Any(i => i.GetProperty("id").GetInt64() == s.ItemA));
        emu.Scan(s.Task, s.EanA);
        await emu.FlushAsync();
        Assert.Equal(2, await f.FactAsync(s.LineA));

        // Новые изменения доходят, прежнее состояние сохранено отдельной копией.
        await f.ScalarAsync<object>("insert into item (code, name) values ('AFTER', 'Новый')");
        Assert.Contains(await emu.SyncAsync("catalog"), p => p.GetProperty("items").GetArrayLength() == 1);
        Assert.Contains(b.List(), x => x.Name.StartsWith("before-restore-", StringComparison.Ordinal));
    }

    [Fact]
    public async Task Copy_from_another_computer_restores_and_syncs()
    {
        var b = await ReadyAsync();
        var s = await f.SeedAsync();
        // Как на прежнем компьютере: счётчик транзакций там ушёл далеко вперёд.
        await f.ScalarAsync<object>("""
            begin; set local session_replication_role = replica;
            update item set rev_xid = '900000000'; update barcode set rev_xid = '900000000'; update package set rev_xid = '900000000'; commit
            """);
        var file = Path.Combine(b.Dir, await b.CreateAsync(default));
        var bytes = await File.ReadAllBytesAsync(file);

        using var form = new MultipartFormDataContent { { new ByteArrayContent(bytes), "file", "copy.dump" } };
        Assert.Equal("/backups?ok=uploaded", (await f.Panel.PostAsync(f.PanelUrl("/backups/upload"), form)).Headers.Location?.OriginalString);
        var uploaded = b.List().First(x => x.Name.StartsWith("uploaded-", StringComparison.Ordinal)).Name;
        await b.RestoreAsync(uploaded);

        using var emu = await f.PairedAsync();
        Assert.Contains(await emu.SyncAsync("catalog"), p => p.GetProperty("items").EnumerateArray().Any(i => i.GetProperty("id").GetInt64() == s.ItemA));

        // ТСД с отметкой прежней базы получает всё сначала, а не пустоту.
        await using var c = await f.Ds.OpenConnectionAsync();
        var first = await ChangeFeed.ReadAsync(c, new SyncCursor(900_000_001, 5), 5000);
        Assert.NotEmpty(first.Changes);
        Assert.True(first.Next.Xid < 900_000_000);
        Assert.Empty((await ChangeFeed.ReadAsync(c, first.Next, 5000)).Changes);
    }

    [Fact]
    public async Task Bad_file_changes_nothing()
    {
        var b = await ReadyAsync();
        var s = await f.SeedAsync();
        using (var form = new MultipartFormDataContent { { new ByteArrayContent("не копия"u8.ToArray()), "file", "x.dump" } })
            Assert.Contains("Это не копия Signa", await (await f.Panel.PostAsync(f.PanelUrl("/backups/upload"), form)).Content.ReadAsStringAsync());

        // Обрезанная копия: заголовок верный, данных не хватает.
        var good = await File.ReadAllBytesAsync(Path.Combine(b.Dir, b.Last!.Name));
        var cut = await b.UploadAsync(new MemoryStream(good[..(good.Length / 2)]), default);
        Assert.Equal("bak.bad_file", (await Assert.ThrowsAsync<BackupException>(() => b.RestoreAsync(cut))).Key);
        Assert.Equal(0, await f.FactAsync(s.LineA)); // база на месте и отвечает
        Assert.Equal(HttpStatusCode.OK, (await f.Panel.GetAsync(f.PanelUrl("/health"))).StatusCode);
        Assert.Equal("bak.not_found", (await Assert.ThrowsAsync<BackupException>(() => b.RestoreAsync("..\\secrets\\pg.pwd"))).Key);
        Assert.Equal(HttpStatusCode.NotFound, (await f.Panel.GetAsync(f.PanelUrl("/backups/file?name=..%5Csecrets%5Cpg.pwd"))).StatusCode);
    }

    [Fact]
    public async Task Second_folder_gets_every_copy_and_old_ones_are_removed()
    {
        var b = await ReadyAsync();
        var dir = Path.Combine(TestPaths.NewTempDir("bak2"), "Signa");
        try
        {
            Assert.Equal("bak.second.path", Assert.Throws<BackupException>(() => b.SetSecondDir("Signa")).Key);
            Assert.Equal("bak.second.same", Assert.Throws<BackupException>(() => b.SetSecondDir(b.Dir + "\\")).Key);
            Assert.Equal("bak.second.denied", Assert.Throws<BackupException>(() => b.SetSecondDir("Q:\\нет-такого-диска")).Key);
            b.SetSecondDir(dir);
            Assert.Equal(dir, b.SecondDir);

            Directory.CreateDirectory(b.Dir);
            for (var i = 1; i <= 20; i++)
            {
                var old = Path.Combine(b.Dir, $"signa-old-{i}.dump");
                await File.WriteAllTextAsync(old, "x");
                File.SetLastWriteTimeUtc(old, DateTime.UtcNow.AddDays(-i));
            }
            var keep = Path.Combine(b.Dir, "pre-migrate-v0001-to-v0002-x.dump");
            await File.WriteAllTextAsync(keep, "x");
            File.SetLastWriteTimeUtc(keep, DateTime.UtcNow.AddDays(-300));

            var name = await b.CreateAsync(default);
            Assert.True(File.Exists(Path.Combine(dir, name)));
            Assert.Null(b.SecondError);
            Assert.Equal(Backups.Keep, b.List().Count(x => x.Name.StartsWith(Backups.DailyPrefix, StringComparison.Ordinal)));
            Assert.True(File.Exists(keep));

            // Диск отключили: основная копия всё равно есть, а проблема видна.
            Directory.Delete(dir, recursive: true);
            await File.WriteAllTextAsync(dir, "вместо папки файл");
            Assert.NotNull(b.Find(await b.CreateAsync(default)));
            Assert.NotNull(b.SecondError);
            Assert.Contains("Копия не попала на второй диск", await f.Panel.GetStringAsync(f.PanelUrl("/")));
        }
        finally
        {
            b.SetSecondDir(null);
            foreach (var x in Directory.GetFiles(b.Dir, "signa-old-*")) File.Delete(x);
            TestPaths.TryDelete(Path.GetDirectoryName(dir)!);
        }
    }

    [Theory]
    [InlineData("ru", "Резервные копии")]
    [InlineData("uz", "Zaxira nusxalar")]
    [InlineData("en", "Backups")]
    public async Task Page_is_translated(string lang, string title)
    {
        await ReadyAsync();
        var page = await f.Panel.GetStringAsync(f.PanelUrl("/backups?lang=" + lang));
        Assert.Contains($"<h1>{title}</h1>", page);
        Assert.DoesNotContain(">bak.", page);
    }
}
