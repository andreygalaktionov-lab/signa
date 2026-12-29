namespace Signa.Exchange.Codes;

/// <summary>Символика из code_type контракта (ean13, datamatrix, …).</summary>
public static class Symbologies
{
    public static Symbology Parse(string? codeType) => (codeType ?? "").ToLowerInvariant().Replace("-", "_") switch
    {
        "ean13" or "ean_13" => Symbology.Ean13,
        "ean8" or "ean_8" => Symbology.Ean8,
        "upca" or "upc_a" => Symbology.UpcA,
        "upce" or "upc_e" => Symbology.UpcE,
        "itf" or "itf14" or "itf_14" => Symbology.Itf,
        "code128" or "code_128" => Symbology.Code128,
        "gs1_128" or "gs1128" => Symbology.Gs1_128,
        "datamatrix" or "data_matrix" => Symbology.DataMatrix,
        "qr" or "qrcode" or "qr_code" => Symbology.Qr,
        "other" => Symbology.Other,
        _ => Symbology.Unknown,
    };
}
