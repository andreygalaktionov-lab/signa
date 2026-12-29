namespace Signa.Exchange.Codes;

/// <summary>Символика, которую сообщил сканер или камера. Unknown — неизвестна (Excel, клавиатурный ввод).</summary>
public enum Symbology { Unknown, Ean13, Ean8, UpcA, UpcE, Itf, Code128, Gs1_128, DataMatrix, Qr, Other }

/// <summary>Что за код: штрихкод товара (GTIN), внутренний код (Code128 и т. п.) или код маркировки (GS1 с серийным номером).</summary>
public enum CodeKind { Gtin, Internal, Marking }

/// <summary>Правила фильтра (профиль «Сбор ШК — строгий» по умолчанию, docs/spec/lite-scope.md).</summary>
public sealed record BarcodeRules
{
    public static readonly BarcodeRules Strict = new();

    public bool AllowQr { get; init; }
    public bool AllowNonGs1DataMatrix { get; init; }
    public int MinLength { get; init; } = 4;
    public int MaxLength { get; init; } = 48;
}

/// <summary>
/// Результат проверки. Ok — код принят: Value — что хранить и искать в barcode.value (GTIN в каноническом виде
/// или внутренний код как есть). Reason — ключ словаря с причиной отказа, Warning — ключ предупреждения.
/// </summary>
public sealed record CodeCheck
{
    public required bool Ok { get; init; }
    public string? Reason { get; init; }
    public string? Warning { get; init; }
    public CodeKind Kind { get; init; }
    public string? Value { get; init; }
    public string? Gtin { get; init; }
    public string? Serial { get; init; }
    /// <summary>Код маркировки без ведущего FNC1/GS и префикса символики, разделители — GS (0x1D).</summary>
    public string? MarkingCode { get; init; }

    /// <summary>Ключ пачки для «один раз в задании»: GTIN-14 + GS + серийный номер (AI 01 + AI 21) — тот же, что у ТСД
    /// (uz.signa.tsd.domain.CodeInput.markKey). Одна пачка с разделителями GS и без, с ведущим GS ML Kit — один ключ.</summary>
    public string? MarkingKey => Kind == CodeKind.Marking && Gtin != null && Serial != null ? Gtin + BarcodeValidator.GS + Serial : null;
    /// <summary>Распознанный вид: ean13, ean8, upca, upce, gtin14, gs1, marking, internal.</summary>
    public string? Type { get; init; }

    internal static CodeCheck Reject(string reason) => new() { Ok = false, Reason = reason };
}

/// <summary>
/// Фильтр мусорных кодов (docs/spec/lite-scope.md): один и тот же на службе (Excel, приём сканов) и, по смыслу, на ТСД.
/// Без выделений памяти сверх результата, без регулярных выражений — микросекунды на код.
/// </summary>
public static class BarcodeValidator
{
    public const char GS = '\u001D';

    public static class Reasons
    {
        public const string Empty = "code.empty";
        public const string Qr = "code.qr";
        public const string Url = "code.url";
        public const string Text = "code.text";
        public const string CheckDigit = "code.check_digit";
        public const string Length = "code.length";
        public const string NotGs1 = "code.not_gs1";
        public const string Sscc = "code.sscc";
        public const string TypeNotAllowed = "code.type";
        public const string InternalStore = "code.internal_store"; // предупреждение
    }

    public static CodeCheck Check(string? raw, Symbology symbology = Symbology.Unknown, bool gs1Flag = false, BarcodeRules? rules = null)
    {
        rules ??= BarcodeRules.Strict;
        var s = (raw ?? "").Trim(' ', '\t', '\r', '\n');
        if (s.Length == 0) return CodeCheck.Reject(Reasons.Empty);

        // Префикс символики AIM (]d2, ]C1, ]Q3, ]E0 …) — его добавляют сканеры, если включено.
        if (s.Length >= 3 && s[0] == ']' && char.IsAsciiLetter(s[1]) && char.IsAsciiDigit(s[2]))
        {
            (symbology, gs1Flag) = FromAim(s[1], s[2], symbology, gs1Flag);
            s = s[3..];
        }

        if (symbology == Symbology.Qr && !rules.AllowQr) return CodeCheck.Reject(Reasons.Qr);
        if (LooksLikeUrl(s)) return CodeCheck.Reject(Reasons.Url);

        // Ведущий FNC1: ML Kit отдаёт GS первым символом, zxing-cpp — флаг gs1 без символа; старые сканеры — «è».
        s = NormalizeGsTokens(s);
        if (s.Length > 0 && s[0] == GS) gs1Flag = true;
        else if (s.Length > 1 && s[0] == 'è' && char.IsAsciiDigit(s[1])) { gs1Flag = true; s = s[1..]; }
        if (s.Length > 0 && s[0] == '(') { var b = FromBracketed(s); if (b != null) { s = b; gs1Flag = true; } }
        s = RestoreGs(s.TrimStart(GS));
        if (s.Length == 0) return CodeCheck.Reject(Reasons.Empty);

        if (!IsPrintableAscii(s, allowGs: true)) return CodeCheck.Reject(Reasons.Text);

        var gs1Like = gs1Flag || s.Contains(GS)
                      || (symbology is Symbology.DataMatrix or Symbology.Gs1_128 && StartsWithGtin(s))
                      || (symbology is Symbology.Unknown && StartsWithGtin(s));
        if (symbology is Symbology.Unknown && !gs1Like && s.Length == 20 && s.StartsWith("00", StringComparison.Ordinal)
            && IsDigits(s))
            gs1Like = true; // SSCC с AI 00 — отклоняется ниже как логистический код
        if (gs1Like)
        {
            var g = CheckGs1(s);
            // Ведущий GS перед обычным EAN (так шлют некоторые сканеры): не GS1, а цифры — проверяем как EAN/UPC.
            if (g.Reason == Reasons.NotGs1 && symbology != Symbology.DataMatrix && !s.Contains(GS) && IsDigits(s))
                return CheckDigits(s, symbology, rules);
            return g;
        }

        if (symbology == Symbology.DataMatrix && !rules.AllowNonGs1DataMatrix) return CodeCheck.Reject(Reasons.NotGs1);
        if (symbology == Symbology.Other) return CodeCheck.Reject(Reasons.TypeNotAllowed);

        if (IsDigits(s)) return CheckDigits(s, symbology, rules);
        if (symbology is Symbology.Ean13 or Symbology.Ean8 or Symbology.UpcA or Symbology.UpcE or Symbology.Itf)
            return CodeCheck.Reject(Reasons.Length);
        return CheckInternal(s, rules);
    }

    /// <summary>
    /// Восстановление GS в коде маркировки, где сканер потерял все разделители, — только точные шаблоны (так же на ТСД,
    /// uz.signa.tsd.scan.Gs.restore): серийный номер 13 знаков и длина строки целиком:
    /// 01 + GTIN-14 + 21 + 13 + 91 + 4 + 92 + 44 (83 знака) и 01 + GTIN-14 + 21 + 13 + 93 + 4 (37 знаков).
    /// Иначе строка не меняется (серийный номер читается до конца строки).
    /// </summary>
    public static string RestoreGs(string s)
    {
        if (s.Contains(GS) || !StartsWithGtin(s) || s.Length < 18 || s[16] != '2' || s[17] != '1') return s;
        const int serialEnd = 18 + 13;
        if (s.Length == 83 && string.CompareOrdinal(s, serialEnd, "91", 0, 2) == 0 && string.CompareOrdinal(s, serialEnd + 6, "92", 0, 2) == 0)
            return s[..serialEnd] + GS + s.Substring(serialEnd, 6) + GS + s[(serialEnd + 6)..];
        if (s.Length == 37 && string.CompareOrdinal(s, serialEnd, "93", 0, 2) == 0)
            return s[..serialEnd] + GS + s[serialEnd..];
        return s;
    }

    private static (Symbology, bool) FromAim(char c, char m, Symbology current, bool gs1) => (c, m) switch
    {
        ('d', '2') or ('d', '5') => (Symbology.DataMatrix, true),
        ('d', _) => (Symbology.DataMatrix, gs1),
        ('C', '1') => (Symbology.Gs1_128, true),
        ('C', _) => (current == Symbology.Unknown ? Symbology.Code128 : current, gs1),
        ('Q', '3') or ('Q', '4') => (Symbology.Qr, true),
        ('Q', _) => (Symbology.Qr, gs1),
        ('E', '4') => (Symbology.Ean8, gs1),
        ('E', _) => (current == Symbology.Unknown ? Symbology.Ean13 : current, gs1),
        ('I', _) => (Symbology.Itf, gs1),
        ('e', _) => (current, true), // GS1 DataBar
        _ => (current, gs1),
    };

    private static CodeCheck CheckGs1(string s)
    {
        if (!Gs1.TryParse(s, out var ais)) return CodeCheck.Reject(Reasons.NotGs1);
        if (ais.Count > 0 && ais[0].Ai == "00") return CodeCheck.Reject(Reasons.Sscc);
        // Код товара или маркировки: AI 01 + GTIN-14 в начале.
        if (ais.Count == 0 || ais[0].Ai != "01") return CodeCheck.Reject(Reasons.NotGs1);
        var gtin = ais[0].Value;
        if (!Gs1.CheckDigitOk(gtin)) return CodeCheck.Reject(Reasons.CheckDigit);
        var serial = ais.FirstOrDefault(a => a.Ai == "21").Value;
        var value = Gs1.Canonical(gtin);
        if (serial != null)
        {
            return new CodeCheck
            {
                Ok = true, Kind = CodeKind.Marking, Type = "marking", Value = value, Gtin = gtin, Serial = serial,
                MarkingCode = s.TrimEnd(GS),
            };
        }
        return new CodeCheck { Ok = true, Kind = CodeKind.Gtin, Type = "gs1", Value = value, Gtin = gtin, Warning = InternalWarning(value) };
    }

    private static CodeCheck CheckDigits(string s, Symbology symbology, BarcodeRules rules)
    {
        switch (symbology)
        {
            case Symbology.Ean13: return Gtin(s, 13, "ean13");
            case Symbology.Ean8: return Gtin(s, 8, "ean8");
            case Symbology.UpcA: return Gtin(s, 12, "upca");
            case Symbology.Itf: return Gtin(s, 14, "gtin14");
            case Symbology.UpcE: return UpcE(s);
            case Symbology.Code128 or Symbology.Gs1_128: return CheckInternal(s, rules);
        }
        // Символика неизвестна: длины EAN/UPC/GTIN обязаны пройти контрольную цифру, остальные — внутренний код.
        return s.Length switch
        {
            8 => Gs1.CheckDigitOk(s) ? Gtin(s, 8, "ean8") : UpcE(s),
            12 => Gtin(s, 12, "upca"),
            13 => Gtin(s, 13, "ean13"),
            14 => Gtin(s, 14, "gtin14"),
            _ => CheckInternal(s, rules),
        };
    }

    private static CodeCheck Gtin(string s, int length, string type)
    {
        if (s.Length != length) return CodeCheck.Reject(Reasons.Length);
        if (!Gs1.CheckDigitOk(s)) return CodeCheck.Reject(Reasons.CheckDigit);
        var value = Gs1.Canonical(s);
        return new CodeCheck { Ok = true, Kind = CodeKind.Gtin, Type = type, Value = value, Gtin = value.PadLeft(14, '0'), Warning = InternalWarning(value) };
    }

    private static CodeCheck UpcE(string s)
    {
        if (s.Length != 8) return CodeCheck.Reject(Reasons.Length);
        var upcA = Gs1.ExpandUpcE(s);
        if (upcA == null || !Gs1.CheckDigitOk(upcA)) return CodeCheck.Reject(Reasons.CheckDigit);
        // Храним как напечатано (8 цифр), GTIN — развёрнутый UPC-A.
        return new CodeCheck { Ok = true, Kind = CodeKind.Gtin, Type = "upce", Value = s, Gtin = upcA.PadLeft(14, '0') };
    }

    private static CodeCheck CheckInternal(string s, BarcodeRules rules)
    {
        if (!IsPrintableAscii(s, allowGs: false)) return CodeCheck.Reject(Reasons.Text);
        if (!s.Any(char.IsAsciiDigit)) return CodeCheck.Reject(Reasons.Text); // слово без единой цифры — текст, а не код (ADR-0009)
        if (s.Length < rules.MinLength || s.Length > rules.MaxLength) return CodeCheck.Reject(Reasons.Length);
        return new CodeCheck { Ok = true, Kind = CodeKind.Internal, Type = "internal", Value = s };
    }

    /// <summary>EAN-13 с префиксом 20–29 — внутренний (весовой) код магазина: не уникален между магазинами.</summary>
    private static string? InternalWarning(string value) =>
        value.Length == 13 && value[0] == '2' ? Reasons.InternalStore : null;

    private static bool StartsWithGtin(string s)
    {
        if (s.Length < 16 || s[0] != '0' || s[1] != '1') return false;
        for (var i = 2; i < 16; i++) if (!char.IsAsciiDigit(s[i])) return false;
        return true;
    }

    private static bool IsDigits(string s)
    {
        foreach (var ch in s) if (!char.IsAsciiDigit(ch)) return false;
        return true;
    }

    /// <summary>Только печатные ASCII без пробела: пробелы, кириллица, эмодзи — признак текста, а не кода.</summary>
    private static bool IsPrintableAscii(string s, bool allowGs)
    {
        foreach (var ch in s)
        {
            if (ch == GS && allowGs) continue;
            if (ch <= ' ' || ch > '~') return false;
        }
        return true;
    }

    private static bool LooksLikeUrl(string s) =>
        s.Contains("://", StringComparison.Ordinal)
        || s.StartsWith("www.", StringComparison.OrdinalIgnoreCase)
        || s.Contains("t.me/", StringComparison.OrdinalIgnoreCase)
        || s.Contains('@')
        || s.StartsWith("http", StringComparison.OrdinalIgnoreCase) && s.Contains(':');

    /// <summary>Текстовые заменители GS: «&lt;GS&gt;», «{GS}», «⟨GS⟩», «\x1d»; ~ и | — только в строке вида GS1.</summary>
    private static string NormalizeGsTokens(string s)
    {
        if (s.Contains('<') || s.Contains('{') || s.Contains('⟨') || s.Contains('\\'))
        {
            s = s.Replace("<GS>", "\u001D", StringComparison.OrdinalIgnoreCase)
                 .Replace("{GS}", "\u001D", StringComparison.OrdinalIgnoreCase)
                 .Replace("⟨GS⟩", "\u001D", StringComparison.Ordinal)
                 .Replace("\\x1d", "\u001D", StringComparison.OrdinalIgnoreCase)
                 .Replace("\\u001d", "\u001D", StringComparison.OrdinalIgnoreCase);
        }
        if ((s.Contains('~') || s.Contains('|')) && StartsWithGtin(s.TrimStart(GS)))
            s = s.Replace('~', GS).Replace('|', GS);
        while (s.Contains("\u001D\u001D", StringComparison.Ordinal)) s = s.Replace("\u001D\u001D", "\u001D", StringComparison.Ordinal);
        return s;
    }

    /// <summary>«(01)046…(21)ABC(93)xyz» → строка GS1 с разделителями GS. null — не скобочная запись.</summary>
    private static string? FromBracketed(string s)
    {
        var sb = new System.Text.StringBuilder(s.Length);
        var i = 0;
        while (i < s.Length)
        {
            if (s[i] != '(') return null;
            var close = s.IndexOf(')', i);
            if (close < 0) return null;
            var ai = s.AsSpan(i + 1, close - i - 1);
            if (ai.Length is < 2 or > 4 || !IsDigits(ai.ToString())) return null;
            var next = s.IndexOf('(', close);
            var value = (next < 0 ? s[(close + 1)..] : s[(close + 1)..next]).Replace(" ", "").Replace("\u001D", "");
            sb.Append(ai).Append(value);
            if (next >= 0 && !Gs1.IsFixedLength(ai.ToString())) sb.Append(GS);
            i = next < 0 ? s.Length : next;
        }
        return sb.Length > 0 ? sb.ToString() : null;
    }
}

/// <summary>Разбор строки элементов GS1 и контрольные цифры.</summary>
public static class Gs1
{
    public readonly record struct Element(string Ai, string Value);

    /// <summary>Контрольная цифра GS1 (EAN, UPC, ITF-14, GTIN, SSCC): веса 3, 1, 3 … справа.</summary>
    public static bool CheckDigitOk(ReadOnlySpan<char> digits)
    {
        if (digits.Length < 2) return false;
        var sum = 0;
        for (int i = digits.Length - 2, w = 3; i >= 0; i--, w = 4 - w)
        {
            var d = digits[i] - '0';
            if ((uint)d > 9) return false;
            sum += d * w;
        }
        var check = digits[^1] - '0';
        return (uint)check <= 9 && (10 - sum % 10) % 10 == check;
    }

    public static bool CheckDigitOk(string digits) => CheckDigitOk(digits.AsSpan());

    /// <summary>
    /// Канонический вид GTIN для поиска в barcode.value: GTIN-14 «0» + EAN-13 → EAN-13, «000000» + EAN-8 → EAN-8,
    /// UPC-A → EAN-13 с ведущим нулём. Так EAN-13 с пачки и GTIN из кода маркировки находят один товар.
    /// </summary>
    public static string Canonical(string gtin)
    {
        var g = gtin.PadLeft(14, '0');
        if (g.StartsWith("000000", StringComparison.Ordinal)) return g[6..];
        return g[0] == '0' ? g[1..] : g;
    }

    /// <summary>UPC-E (8 цифр с системной и контрольной) → UPC-A (12 цифр). null — не UPC-E.</summary>
    public static string? ExpandUpcE(string e)
    {
        if (e.Length != 8 || (e[0] != '0' && e[0] != '1')) return null;
        var d = e.AsSpan(1, 6);
        var mfr = d[5] switch
        {
            '0' or '1' or '2' => $"{d[0]}{d[1]}{d[5]}0000{d[2]}{d[3]}{d[4]}",
            '3' => $"{d[0]}{d[1]}{d[2]}00000{d[3]}{d[4]}",
            '4' => $"{d[0]}{d[1]}{d[2]}{d[3]}00000{d[4]}",
            _ => $"{d[0]}{d[1]}{d[2]}{d[3]}{d[4]}0000{d[5]}",
        };
        return $"{e[0]}{mfr}{e[7]}";
    }

    /// <summary>Длина значения для AI с предопределённой длиной (таблица GS1 General Specifications 7.8.4); иначе 0.</summary>
    private static int FixedValueLength(string ai) => ai[..2] switch
    {
        "00" => 18,
        "01" or "02" or "03" => 14,
        "04" => 16,
        "11" or "12" or "13" or "14" or "15" or "16" or "17" or "18" or "19" => 6,
        "20" => 2,
        "31" or "32" or "33" or "34" or "35" or "36" => 6,
        "41" => 13,
        _ => 0,
    };

    internal static bool IsFixedLength(string ai) => ai.Length >= 2 && FixedValueLength(ai) > 0;

    /// <summary>Длина самого AI: 2, 3 или 4 цифры по первым двум.</summary>
    private static int AiLength(ReadOnlySpan<char> s)
    {
        var p = s[..2];
        if (p is "23" or "24" or "25" or "40" or "41" or "42" or "43") return 3;
        if (p[0] == '3' && p[1] >= '1' && p[1] <= '6' || p[0] == '3' && p[1] == '9') return 4;
        if (p is "70" or "71" or "72" or "80" or "81" or "82") return 4;
        return 2;
    }

    public static bool TryParse(string s, out List<Element> elements)
    {
        elements = new List<Element>(4);
        var i = 0;
        while (i < s.Length)
        {
            if (s[i] == BarcodeValidator.GS) { i++; continue; }
            if (i + 2 > s.Length || !char.IsAsciiDigit(s[i]) || !char.IsAsciiDigit(s[i + 1])) return false;
            var aiLen = AiLength(s.AsSpan(i));
            if (i + aiLen > s.Length) return false;
            var ai = s.Substring(i, aiLen);
            foreach (var ch in ai) if (!char.IsAsciiDigit(ch)) return false;
            i += aiLen;
            var fixedLen = FixedValueLength(ai);
            string value;
            if (fixedLen > 0)
            {
                if (i + fixedLen > s.Length) return false;
                value = s.Substring(i, fixedLen);
                i += fixedLen;
                if (ai[..2] is "00" or "01" or "02" or "03" or "04" or "11" or "12" or "13" or "15" or "16" or "17" or "20" or "41"
                    || ai[0] == '3')
                {
                    foreach (var ch in value) if (!char.IsAsciiDigit(ch)) return false;
                }
            }
            else
            {
                var end = s.IndexOf(BarcodeValidator.GS, i);
                if (end < 0) end = s.Length;
                value = s[i..end];
                i = end;
            }
            elements.Add(new Element(ai, value));
        }
        return elements.Count > 0;
    }
}
