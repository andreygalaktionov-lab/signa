using System.Text.Json;
using System.Text.RegularExpressions;
using Signa.Exchange.Codes;

namespace Signa.Tests;

/// <summary>Фильтр мусорных кодов (docs/spec/lite-scope.md).</summary>
public sealed partial class BarcodeValidatorTests
{
    private const char GS = '\u001D';

    // Реальные коды ASL Belgisi с замера пробника 0.3.0 (ML Kit отдаёт ведущий GS, zxing-cpp — флаг gs1 без него).
    private const string MlKit = "\u001D010478000000001421lNLHLmvLVwnev\u001D919jBD\u001D92tytoWeKtgatfShSIgYwLIpDKsCxn7c9v9QRocZ8TwbHE";
    private const string Zxing = "010478000000001421yBNQButEaG3jM\u001D9107G3\u001D92d1cYEpSNWZ=1j3MsLBlN2WoKHHOyoHNX2zcUk4ZYLt0r";

    [Fact]
    public void Marking_code_from_ml_kit_with_leading_gs()
    {
        var r = BarcodeValidator.Check(MlKit, Symbology.DataMatrix);
        Assert.True(r.Ok);
        Assert.Equal(CodeKind.Marking, r.Kind);
        Assert.Equal("04780000000014", r.Gtin);
        Assert.Equal("4780000000014", r.Value); // ищется так же, как EAN-13 с пачки
        Assert.Equal("lNLHLmvLVwnev", r.Serial);
        Assert.Equal(MlKit[1..], r.MarkingCode);
    }

    [Fact]
    public void Marking_code_from_zxing_with_gs1_flag_and_without_leading_gs()
    {
        var r = BarcodeValidator.Check(Zxing, Symbology.DataMatrix, gs1Flag: true);
        Assert.True(r.Ok);
        Assert.Equal(("04780000000014", "yBNQButEaG3jM"), (r.Gtin, r.Serial));
        Assert.Equal(Zxing, r.MarkingCode);
        // Тот же код без флага и без символики (из Excel) распознаётся по содержимому.
        Assert.Equal(r with { }, BarcodeValidator.Check(Zxing) with { });
        // Оба вида дают одинаковый код маркировки — уникальность в задании не обойти разными сканерами.
        Assert.Equal(BarcodeValidator.Check("\u001D" + Zxing, Symbology.DataMatrix).MarkingCode, r.MarkingCode);
        Assert.Equal(BarcodeValidator.Check("]d2" + Zxing).MarkingCode, r.MarkingCode);
    }

    [Theory]
    [InlineData("4780000005019", "ean13", "4780000005019")]
    [InlineData("4601234567893", "ean13", "4601234567893")]
    [InlineData("46012340", "ean8", "46012340")]
    [InlineData("036000291452", "upca", "0036000291452")]
    [InlineData("04252614", "upce", "04252614")]
    [InlineData("14601234567890", "gtin14", "14601234567890")]
    [InlineData("04601234567893", "gtin14", "4601234567893")]
    [InlineData("0104601234567893", "gs1", "4601234567893")]
    [InlineData("]C1010460123456789310LOT42", "gs1", "4601234567893")]
    [InlineData("(01)04601234567893(3102)000750", "gs1", "4601234567893")]
    [InlineData("ART-0042", "internal", "ART-0042")]
    [InlineData("9912345", "internal", "9912345")]
    public void Accepted_codes(string raw, string type, string value)
    {
        var r = BarcodeValidator.Check(raw);
        Assert.True(r.Ok, r.Reason);
        Assert.Equal((type, value), (r.Type, r.Value));
    }

    [Theory]
    [InlineData("", BarcodeValidator.Reasons.Empty)]
    [InlineData("   ", BarcodeValidator.Reasons.Empty)]
    [InlineData("\u001D", BarcodeValidator.Reasons.Empty)]
    [InlineData("https://bahor.uz/promo", BarcodeValidator.Reasons.Url)]
    [InlineData("www.bahor.uz", BarcodeValidator.Reasons.Url)]
    [InlineData("t.me/bahor_uz", BarcodeValidator.Reasons.Url)]
    [InlineData("info@bahor.uz", BarcodeValidator.Reasons.Url)]
    [InlineData("Сок яблочный", BarcodeValidator.Reasons.Text)]
    [InlineData("ABC-123 !", BarcodeValidator.Reasons.Text)]
    [InlineData("КОД1234", BarcodeValidator.Reasons.Text)]
    [InlineData("4601234567890", BarcodeValidator.Reasons.CheckDigit)]
    [InlineData("46012341", BarcodeValidator.Reasons.CheckDigit)]
    [InlineData("036000291453", BarcodeValidator.Reasons.CheckDigit)]
    [InlineData("0104601234567890215ABC", BarcodeValidator.Reasons.CheckDigit)]
    [InlineData("00046087650000000028", BarcodeValidator.Reasons.Sscc)]
    [InlineData("]C100046087650000000028", BarcodeValidator.Reasons.Sscc)]
    [InlineData("A12", BarcodeValidator.Reasons.Length)]
    [InlineData("ABC", BarcodeValidator.Reasons.Text)]
    [InlineData("A123456789012345678901234567890123456789012345678", BarcodeValidator.Reasons.Length)]
    public void Rejected_codes(string raw, string reason)
    {
        var r = BarcodeValidator.Check(raw);
        Assert.False(r.Ok);
        Assert.Equal(reason, r.Reason);
    }

    [Fact]
    public void Qr_is_rejected_by_default_even_with_product_content_and_allowed_explicitly()
    {
        Assert.Equal(BarcodeValidator.Reasons.Qr, BarcodeValidator.Check("4780000005019", Symbology.Qr).Reason);
        Assert.Equal(BarcodeValidator.Reasons.Qr, BarcodeValidator.Check("]Q1https://x.uz").Reason);
        Assert.True(BarcodeValidator.Check("LABEL-0001", Symbology.Qr, rules: new BarcodeRules { AllowQr = true }).Ok);
        // Ссылка запрещена для любого типа, даже если QR разрешены.
        Assert.Equal(BarcodeValidator.Reasons.Url,
            BarcodeValidator.Check("https://x.uz", Symbology.Qr, rules: new BarcodeRules { AllowQr = true }).Reason);
    }

    [Fact]
    public void Datamatrix_without_gs1_is_rejected_and_symbology_rules_apply()
    {
        Assert.Equal(BarcodeValidator.Reasons.Text, BarcodeValidator.Check("PROMO").Reason);
        Assert.Equal(BarcodeValidator.Reasons.Text, BarcodeValidator.Check("HELLO_WORLD", Symbology.Code128).Reason);
        Assert.Equal(BarcodeValidator.Reasons.NotGs1, BarcodeValidator.Check("SOME-LABEL-123", Symbology.DataMatrix).Reason);
        Assert.Equal(BarcodeValidator.Reasons.NotGs1, BarcodeValidator.Check("\u001D9912345", Symbology.DataMatrix).Reason);
        Assert.Equal(BarcodeValidator.Reasons.Length, BarcodeValidator.Check("478000000501", Symbology.Ean13).Reason);
        Assert.Equal(BarcodeValidator.Reasons.TypeNotAllowed, BarcodeValidator.Check("ABC12345", Symbology.Other).Reason);
        // Code128 из цифр — внутренний код, контрольная EAN не применяется.
        var c128 = BarcodeValidator.Check("4601234567890", Symbology.Code128);
        Assert.True(c128.Ok);
        Assert.Equal(CodeKind.Internal, c128.Kind);
    }

    [Fact]
    public void Store_internal_ean_is_accepted_with_warning()
    {
        var r = BarcodeValidator.Check("2212345012343");
        Assert.True(r.Ok);
        Assert.Equal(BarcodeValidator.Reasons.InternalStore, r.Warning);
        Assert.Null(BarcodeValidator.Check("4780000005019").Warning);
    }

    [Fact]
    public void Gtin_canonical_form_matches_ean_and_marking()
    {
        Assert.Equal("4780000005019", Gs1.Canonical("04780000005019"));
        Assert.Equal("46012340", Gs1.Canonical("00000046012340"));
        Assert.Equal("14601234567890", Gs1.Canonical("14601234567890"));
        Assert.Equal("0036000291452", Gs1.Canonical("036000291452"));
        Assert.Equal("042100005264", Gs1.ExpandUpcE("04252614"));
    }

    [Fact]
    public void Validation_is_fast()
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        for (var i = 0; i < 100_000; i++)
        {
            BarcodeValidator.Check(MlKit, Symbology.DataMatrix);
            BarcodeValidator.Check("4780000005019");
        }
        sw.Stop();
        // Бюджет фильтра на ТСД — < 1 мс на код; здесь 200 000 проверок.
        Assert.True(sw.Elapsed < TimeSpan.FromSeconds(2), $"{sw.ElapsedMilliseconds} ms");
    }

    // ------------------------------------------------------------------ корпус VTcloud

    /// <summary>
    /// Где правила Signa (lite-scope.md) сознательно расходятся с разбором VTcloud: там нет понятия внутреннего кода
    /// (Code128 магазина), а GTIN в коде маркировки не проверяется контрольной цифрой.
    /// </summary>
    private static readonly Dictionary<string, string> SignaDiffers = new()
    {
        ["9912345"] = "internal",
        ["123456789"] = "internal",
        ["4601234567893X"] = "internal",
        ["00123"] = "internal",
        ["{SSCC1}"] = "internal",
        ["046087650000000028"] = "internal",
        ["00ABCDEFGHIJKLMNOPQR"] = "internal",
    };

    [Fact]
    public void Vtcloud_parse_corpus()
    {
        using var doc = JsonDocument.Parse(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "Data", "vtcloud-parse-codes.json")));
        var n = 0;
        foreach (var c in doc.RootElement.GetProperty("cases").EnumerateArray())
        {
            var raw = c.GetProperty("raw").GetString()!;
            var e = c.GetProperty("expect");
            var type = e.GetProperty("type").GetString();
            var r = BarcodeValidator.Check(Expand(raw));
            n++;

            if (SignaDiffers.TryGetValue(raw, out var signaType))
            {
                Assert.True(r.Ok && r.Type == signaType, $"{raw}: {r.Reason} {r.Type}");
                continue;
            }
            switch (type)
            {
                case "km":
                    var gtin = e.GetProperty("gtin").GetString()!;
                    if (Gs1.CheckDigitOk(gtin))
                    {
                        Assert.True(r.Ok, $"{raw}: {r.Reason}");
                        Assert.Equal(CodeKind.Marking, r.Kind);
                        Assert.Equal(gtin, r.Gtin);
                        var serial = e.GetProperty("serial").GetString()!;
                        // Код без GS по точному шаблону ЧЗ/ASL (серийный 13 + 91/92 или 93): Signa восстанавливает GS, как ТСД,
                        // а vtcloud читает серийный номер до конца строки.
                        if (r.Serial != serial && !Expand(raw).Contains(BarcodeValidator.GS)
                            && BarcodeValidator.RestoreGs(Expand(raw).TrimStart(BarcodeValidator.GS)) != Expand(raw).TrimStart(BarcodeValidator.GS))
                            Assert.Equal(serial[..13], r.Serial);
                        else
                            Assert.Equal(serial, r.Serial);
                    }
                    else
                    {
                        Assert.Equal(BarcodeValidator.Reasons.CheckDigit, r.Reason); // Signa строже: неверный GTIN — не код маркировки
                    }
                    break;
                case "ean" or "upc" or "itf" or "weight":
                    Assert.True(r.Ok, $"{raw}: {r.Reason}");
                    Assert.Equal(Gs1.Canonical(e.GetProperty("barcode").GetString()!.PadLeft(8, '0')), Gs1.Canonical(r.Value!));
                    break;
                default: // sscc и unknown: в лайт-версии это не код товара
                    Assert.False(r.Ok, $"{raw} should be rejected, got {r.Type} {r.Value}");
                    break;
            }
        }
        Assert.True(n >= 50, $"corpus has {n} cases");
    }

    [GeneratedRegex(@"\{([^}]+)\}")]
    private static partial Regex Token();

    /// <summary>Подстановки корпуса — как в VTcloud backend/tests/test_scenarios.py.</summary>
    private static string Expand(string raw) => Token().Replace(raw, m =>
    {
        var t = m.Groups[1].Value;
        if (t == "GS") return GS.ToString();
        if (t.StartsWith("SSCC", StringComparison.Ordinal)) return Sscc(int.Parse(t[4..]));
        if (t[0] == 'S')
        {
            var s = Sscc(int.Parse(t[1..].TrimEnd('x')));
            if (t.EndsWith('x')) s = s[..17] + (s[17] != '0' ? "0" : "1");
            return "00" + s;
        }
        var parts = t.Split(':', 3);
        return t[0] == 'K' ? $"01{parts[1]}21{parts[2]}{GS}91ABCD{GS}92{new string('Z', 44)}" : $"01{parts[1]}21{parts[2]}";
    });

    private static string Sscc(int n)
    {
        var body = "0" + "4608765" + n.ToString("D9");
        for (var c = 0; c <= 9; c++)
            if (Gs1.CheckDigitOk(body + c)) return body + c;
        throw new InvalidOperationException();
    }

    [Theory]
    // Без GS, 37 знаков (короткий крипто-хвост) и 83 знака (91/92) — GS восстанавливается; иначе строка не меняется.
    [InlineData("010460123456789321ABCDEFGHJKLMN93AbCd", "010460123456789321ABCDEFGHJKLMN\u001D93AbCd")]
    [InlineData("010460123456789321ABCDEFGHJKLMN91EE0792AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        "010460123456789321ABCDEFGHJKLMN\u001D91EE07\u001D92AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")]
    [InlineData("010460123456789321ABCDEFGHJKLMN93AbC", "010460123456789321ABCDEFGHJKLMN93AbC")]
    [InlineData("010460123456789321ABC\u001D93AbCd", "010460123456789321ABC\u001D93AbCd")]
    public void Lost_gs_is_restored_by_exact_templates(string input, string expected) =>
        Assert.Equal(expected, BarcodeValidator.RestoreGs(input));

    [Fact]
    public void Marking_key_is_gtin_and_serial()
    {
        var withGs = "010460123456789321ABCDEFGHJKLMN\u001D93AbCd";
        var key = BarcodeValidator.Check(withGs, Symbology.DataMatrix).MarkingKey;
        Assert.Equal("04601234567893\u001DABCDEFGHJKLMN", key);
        foreach (var same in new[] { withGs.Replace("\u001D", ""), "\u001D" + withGs, withGs.Replace("\u001D", "<GS>"), "]d2" + withGs })
            Assert.Equal(key, BarcodeValidator.Check(same, Symbology.Unknown).MarkingKey);
        Assert.Null(BarcodeValidator.Check("4601234567893", Symbology.Ean13).MarkingKey);
    }
}
