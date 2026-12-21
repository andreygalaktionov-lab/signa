package uz.signa.spike.scan

/**
 * Пресеты сканеров ТСД: действие рассылки (broadcast) и ключи данных. Порт таблицы VTcloud
 * (frontend/src/lib/scan-presets.ts; там же источники каждой записи). confirmed = false — действие и ключ взяты из
 * открытых списков, на устройстве не проверены. Приложение слушает ВСЕ действия сразу, ключи — сначала ключи
 * записей с этим действием, затем все известные ([ANY_KEYS] / [ANY_BYTES]).
 */
data class Preset(
    val id: String,
    val label: String,
    val actions: List<String>,
    val extras: List<String>,
    val bytes: List<String> = emptyList(),
    val categories: List<String> = emptyList(),
    val makers: List<String> = emptyList(),
    val model: Regex? = null,
    val confirmed: Boolean = false,
)

object Presets {
    /** Своё действие Signa: вписывается в настройки сканера, где действие задаётся вручную (Meferi, Zebra и т. п.). */
    const val OWN_ACTION = "uz.signa.SCAN"

    val ALL: List<Preset> = listOf(
        Preset("urovo_dt40", "Urovo DT40", listOf("android.intent.ACTION_DECODE_DATA"), listOf("barcode_string"),
            bytes = listOf("barcode"), makers = listOf("urovo", "ubx"), model = Regex("DT40", RegexOption.IGNORE_CASE), confirmed = true),
        Preset("urovo", "Urovo", listOf("android.intent.ACTION_DECODE_DATA", "urovo.rcv.message"), listOf("barcode_string"),
            bytes = listOf("barcode", "barocode"), makers = listOf("urovo", "ubx"), confirmed = true),
        Preset("meferi", "Meferi", listOf(OWN_ACTION), listOf("data", "barcode_string", "barcodeData", "value"),
            bytes = listOf("barcode"), makers = listOf("meferi")),
        Preset("zebra", "Zebra (DataWedge)", listOf(OWN_ACTION), listOf("com.symbol.datawedge.data_string"),
            bytes = listOf("com.symbol.datawedge.decode_data"), makers = listOf("zebra technologies", "zebra", "symbol"), confirmed = true),
        Preset("honeywell", "Honeywell",
            listOf("com.honeywell.decode.intent.action.EDIT_DATA", "com.honeywell.intent.action.SCAN_RESULT"), listOf("data"),
            bytes = listOf("dataBytes"), categories = listOf("com.honeywell.decode.intent.category.DEFAULT"),
            makers = listOf("honeywell", "intermec"), confirmed = true),
        Preset("newland", "Newland", listOf("nlscan.action.SCANNER_RESULT"), listOf("SCAN_BARCODE1"),
            makers = listOf("newland"), confirmed = true),
        Preset("chainway", "Chainway", listOf("com.scanner.broadcast"), listOf("data"),
            makers = listOf("chainway"), confirmed = true),
        Preset("idata", "iData", listOf(IdataIntents.RESULT), listOf("value"),
            makers = listOf("idata"), confirmed = true),
        Preset("seuic", "Seuic (AUTOID)",
            listOf("com.android.server.scannerservice.broadcast", "com.android.scanner.broadcast",
                "com.seuic.scanner.action.SCANNER_RESULT", "action_barcode_broadcast"),
            listOf("scannerdata", "m3scannerdata"), makers = listOf("seuic", "autoid"), confirmed = true),
        Preset("sunmi", "Sunmi", listOf("com.sunmi.scanner.ACTION_DATA_CODE_RECEIVED"), listOf("data"),
            bytes = listOf("source_byte"), makers = listOf("sunmi")),
        Preset("cipherlab", "CipherLab", listOf("com.cipherlab.barcodebaseapi.PASS_DATA_2_APP"), listOf("Decoder_Data"),
            makers = listOf("cipherlab")),
        Preset("datalogic", "Datalogic", listOf("com.datalogic.decodewedge.decode_action"),
            listOf("com.datalogic.decode.intentwedge.barcode_string"),
            categories = listOf("com.datalogic.decodewedge.decode_category"), makers = listOf("datalogic")),
        Preset("bluebird", "Bluebird",
            listOf("kr.co.bluebird.android.bbapi.action.BARCODE_CALLBACK_DECODING_DATA", "kr.co.bluebird.android.bbkey.BARCODE"),
            listOf("EXTRA_BARCODE_DECODING_DATA"), bytes = listOf("EXTRA_BARCODE_DECODING_DATA"), makers = listOf("bluebird")),
        Preset("unitech", "Unitech", listOf("unitech.scanservice.data"), listOf("unitech.scanservice.data", "text"),
            makers = listOf("unitech"), confirmed = true),
        Preset("speedata", "Speedata", listOf("com.spd.action.SCAN_CALLBACK"), listOf("scannerdata"), makers = listOf("speedata")),
        Preset("panlian", "Panlian / старые Urovo", listOf("scan.rcv.message"), emptyList(),
            bytes = listOf("barocode"), makers = listOf("panlian")),
        Preset("athesi", "Athesi", listOf("com.android.serial.BARCODEPORT_RECEIVEDDATA_ACTION"), listOf("DATA"),
            makers = listOf("athesi")),
        Preset("other", "Other (open lists)",
            listOf("com.android.server.scannerservice.shinow", "com.ehsy.warehouse.action.BARCODE_DATA",
                "com.android.scanner.service_settings", "android.intent.ACTION_SCAN_OUTPUT"), emptyList()),
        Preset("m3", "M3 Mobile", listOf("com.android.server.scannerservice.broadcast"), listOf("m3scannerdata"),
            makers = listOf("m3 mobile", "m3mobile"), confirmed = true),
        Preset("atol", "ATOL", listOf("com.xcheng.scanner.action.BARCODE_DECODING_BROADCAST"), emptyList(),
            bytes = listOf("EXTRA_BARCODE_DECODING_DATA"), makers = listOf("atol"), confirmed = true),
        // Производители без подтверждённого действия: работают общим списком действий или клавиатурой.
        Preset("mertech", "Mertech", emptyList(), emptyList(), makers = listOf("mertech")),
        Preset("pointmobile", "Point Mobile", emptyList(), emptyList(), makers = listOf("point mobile", "pointmobile")),
    )

    /** Все известные ключи строки с кодом. */
    val ANY_KEYS: List<String> = (ALL.flatMap { it.extras } + listOf(
        "barcode_string", "value", "data", "scannerdata", "SCAN_BARCODE1", "com.symbol.datawedge.data_string", "decode_data",
        "Decoder_Data", "barcodeData", "barcode_display_data", "SCAN_DECODE_DATA", "data_string", "scan_data", "SCAN_BARCODE",
        "SCAN_RESULT", "BARCODE", "com.sunmi.scanner.data",
    )).distinct()

    /** Все известные ключи байтового массива с кодом. */
    val ANY_BYTES: List<String> = (ALL.flatMap { it.bytes } + listOf("barcode", "barocode", "decode_data", "dataBytes")).distinct()

    fun actions(presets: List<Preset> = ALL): List<String> = presets.flatMap { it.actions }.filter { it.isNotEmpty() }.distinct()

    fun categories(presets: List<Preset> = ALL): List<String> = presets.flatMap { it.categories }.distinct()

    /** Запись производителя устройства (Build.MANUFACTURER / BRAND / MODEL) — для диагностики. */
    fun byMaker(manufacturer: String?, brand: String?, model: String?): Preset? {
        val makers = listOfNotNull(manufacturer, brand).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val found = ALL.filter { p -> p.makers.any { m -> makers.any { it == m || it.startsWith(m) } } }
        return found.firstOrNull { it.model?.containsMatchIn(model.orEmpty()) == true } ?: found.firstOrNull { it.model == null }
    }
}

/**
 * Управляющие интенты iData iScan (порт IdataIntents.java из VTcloud): extra-ключ равен действию.
 * BARCODEOUTPUT = 1 — вывод рассылкой SCANRESULT (value — код, type — символика), 0 — эмуляция клавиатуры («Фокус»).
 */
object IdataIntents {
    const val OUTPUT = "android.intent.action.BARCODEOUTPUT"
    const val ENABLE = "android.intent.action.BARCODESCAN"
    const val RESULT = "android.intent.action.SCANRESULT"
    const val OUTPUT_BROADCAST = 1
}
