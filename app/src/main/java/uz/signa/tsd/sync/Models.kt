package uz.signa.tsd.sync

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import uz.signa.tsd.domain.DiscKind
import uz.signa.tsd.domain.DiscLine
import uz.signa.tsd.domain.DiscSummary
import uz.signa.tsd.domain.OpPolicy
import uz.signa.tsd.domain.Qty

// Данные контракта ТСД (contracts/tsd-api-v1.md), разобранные из JSON. Без Android: тот же разбор проверяют JVM-тесты.

data class SUser(val uuid: String, val name: String, val role: String, val pinHash: String?, val badgeHash: String?, val lang: String, val deleted: Boolean)
data class SWarehouse(val id: Long, val name: String, val deleted: Boolean)
data class SSetting(val key: String, val scope: String, val valueJson: String)
data class STask(val uuid: String, val kind: String, val number: String, val date: String?, val warehouse: Long?, val status: String, val version: Int, val counterparty: String? = null)
data class SItem(val id: Long, val code: String, val article: String, val name: String, val usesMarking: Boolean, val deleted: Boolean, val unit: String = "", val measured: Boolean? = null)
/** factor — в тысячных (Qty). */
data class SPackage(val id: Long, val item: Long, val name: String, val factor: Long, val deleted: Boolean)
data class SBarcode(val id: Long, val value: String, val item: Long, val pkg: Long?, val deleted: Boolean)

data class SyncPage(
    val scope: String,
    val cursor: String,
    val hasMore: Boolean,
    val users: List<SUser> = emptyList(),
    val warehouses: List<SWarehouse> = emptyList(),
    val settings: List<SSetting> = emptyList(),
    val tasks: List<STask> = emptyList(),
    val items: List<SItem> = emptyList(),
    val packages: List<SPackage> = emptyList(),
    val barcodes: List<SBarcode> = emptyList(),
) {
    val rows: Int get() = users.size + warehouses.size + settings.size + tasks.size + items.size + packages.size + barcodes.size
}

/** Строка задания со службы (в единицах своей упаковки). */
data class FLine(val id: Long, val item: Long, val pkg: Long?, val plan: BigDecimal?, val fact: BigDecimal, val removed: Boolean, val added: Boolean = false)

/**
 * Строка на ТСД: одна на товар, в базовых единицах (сумма строк товара по упаковкам × коэффициент). editable — у товара
 * одна строка службы в базовых единицах: её можно задать / обнулить (set_qty и reset_line относятся к одной строке).
 * Количества — в тысячных (Qty). added — строка добавлена сканом («товар не из задания»).
 */
data class ItemLine(val item: Long, val lineId: Long, val plan: Long, val fact: Long, val lineNo: Int, val editable: Boolean = true, val added: Boolean = false)

data class FullTask(
    val uuid: String,
    val version: Int,
    val kind: String,
    val number: String,
    val date: String?,
    val warehouse: String?,
    val status: String,
    val showPlan: Boolean,
    val lines: List<FLine>,
    val items: List<SItem>,
    val packages: List<SPackage>,
    val barcodes: List<SBarcode>,
    val executors: List<String>,
    val counterparty: String? = null,
) {
    /**
     * Строки по товарам в базовых единицах. Строку убрали из документа: если по ней уже что-то отсканировано, она остаётся
     * без плана, как «не из задания», — кладовщик должен увидеть, что убрать; иначе не показывается.
     */
    fun itemLines(): List<ItemLine> {
        val factor = packages.associate { it.id to it.factor }
        val out = LinkedHashMap<Long, ItemLine>()
        var no = 0
        for (l in lines) {
            if (l.removed && l.fact.signum() == 0) continue
            val added = l.added || l.removed
            val f = BigDecimal.valueOf(l.pkg?.let { factor[it] } ?: Qty.ONE, 3)
            val plan = Qty.of((l.plan?.takeIf { !l.removed } ?: BigDecimal.ZERO).multiply(f))
            val fact = Qty.of(l.fact.multiply(f))
            val old = out[l.item]
            out[l.item] = if (old == null) ItemLine(l.item, l.id, plan, fact, ++no, editable = l.pkg == null, added = added)
            else old.copy(plan = old.plan + plan, fact = old.fact + fact, lineId = if (l.pkg == null) l.id else old.lineId,
                editable = false, added = old.added && added)
        }
        return out.values.toList()
    }
}

data class TaskListEntry(
    val uuid: String, val number: String, val date: String?, val warehouse: String?, val status: String,
    val lines: Int, val fact: BigDecimal, val plan: BigDecimal?, val executors: List<String>, val multi: Boolean,
    val counterparty: String? = null,
)

object Parse {
    fun page(j: JSONObject): SyncPage = SyncPage(
        scope = j.optString("scope", "base"),
        cursor = j.getString("cursor"),
        hasMore = j.optBoolean("has_more", false),
        users = j.list("users") { SUser(it.getString("uuid"), it.optString("name"), it.optString("role", "picker"), it.str("pin_hash"), it.str("badge_hash"), it.optString("lang", "ru"), it.optBoolean("deleted")) },
        warehouses = j.list("warehouses") { SWarehouse(it.getLong("id"), it.optString("name"), it.optBoolean("deleted")) },
        settings = j.list("settings") { SSetting(it.getString("key"), it.optString("scope", "global"), it.opt("value")?.let(::jsonText) ?: "null") },
        tasks = j.list("tasks") { STask(it.getString("uuid"), it.optString("kind"), it.optString("number"), it.str("date"), it.optLongOrNull("warehouse"), it.optString("status"), it.optInt("version"), it.str("counterparty")) },
        items = j.list("items") { item(it) },
        packages = j.list("packages") { pkg(it) },
        barcodes = j.list("barcodes") { barcode(it) },
    )

    fun fullTask(j: JSONObject): FullTask = FullTask(
        uuid = j.getString("uuid"),
        version = j.optInt("version"),
        kind = j.optString("kind"),
        number = j.optString("number"),
        date = j.str("date"),
        warehouse = j.str("warehouse"),
        status = j.optString("status"),
        showPlan = j.optJSONObject("settings")?.optBoolean("show_plan", false) ?: false,
        lines = j.list("lines") { FLine(it.getLong("id"), it.getLong("item"), it.optLongOrNull("package"), it.dec("plan"), it.dec("fact") ?: BigDecimal.ZERO, it.optBoolean("removed"), it.optBoolean("added")) },
        items = j.list("items") { item(it) },
        packages = j.list("packages") { pkg(it) },
        barcodes = j.list("barcodes") { barcode(it) },
        executors = j.list("executors") { e -> listOfNotNull(e.str("device"), e.str("user")).joinToString(" / ") },
        counterparty = j.str("counterparty"),
    )

    /**
     * Сводка расхождений службы (GET /tasks/{uuid}/discrepancies): количества по товару в базовых единицах.
     * Незнакомый вид строки пропускается.
     */
    fun discrepancies(j: JSONObject, policy: OpPolicy): DiscSummary {
        val lines = j.list("lines") { o ->
            val kind = when (o.optString("kind")) { "shortage" -> DiscKind.SHORTAGE; "surplus" -> DiscKind.SURPLUS; "foreign" -> DiscKind.FOREIGN; else -> null }
            kind?.let {
                DiscLine(o.getLong("item"), it, o.dec("plan")?.let(Qty::of),
                    Qty.of(o.dec("fact") ?: BigDecimal.ZERO),
                    o.optJSONArray("lines")?.let { a -> (0 until a.length()).map { k -> a.getLong(k) } }.orEmpty())
            }
        }.filterNotNull()
        // Блокирует служба (blocked) — по своей текущей настройке; если поля нет, решает настройка из sync.
        val blocked = if (j.has("blocked")) !j.isNull("blocked") else DiscSummary.blocked(lines, policy.copy(shortage = j.optString("shortage", policy.shortage)))
        return DiscSummary(lines, j.optInt("total"), j.optInt("matched"), blocked, fromService = true, overBlocked = j.str("blocked") == "err.over_finish")
    }

    fun taskList(a: JSONArray): List<TaskListEntry> = (0 until a.length()).map { i ->
        val it = a.getJSONObject(i)
        TaskListEntry(it.getString("uuid"), it.optString("number"), it.str("date"), it.str("warehouse"), it.optString("status"),
            it.optInt("lines"), it.dec("fact") ?: BigDecimal.ZERO, it.dec("plan"),
            it.optJSONArray("executors")?.let { e -> (0 until e.length()).map { k -> e.getString(k) } }.orEmpty(), it.optBoolean("multi_executor"), it.str("counterparty"))
    }

    private fun item(it: JSONObject) = SItem(it.getLong("id"), it.optString("code"), it.str("article").orEmpty(), it.optString("name"), it.optBoolean("uses_marking"), it.optBoolean("deleted"), it.str("unit").orEmpty(),
        if (it.isNull("measured")) null else it.getBoolean("measured"))
    private fun pkg(it: JSONObject) = SPackage(it.getLong("id"), it.getLong("item"), it.optString("name"), factor(it.dec("factor")), it.optBoolean("deleted"))
    private fun barcode(it: JSONObject) = SBarcode(it.getLong("id"), it.getString("value"), it.getLong("item"), it.optLongOrNull("package"), it.optBoolean("deleted"))

    /** Коэффициент упаковки в тысячных; больше нуля. */
    fun factor(d: BigDecimal?): Long = Qty.of(d ?: BigDecimal.ONE).coerceAtLeast(1)

    private fun jsonText(v: Any): String = when (v) {
        is String -> JSONObject.quote(v)
        JSONObject.NULL -> "null"
        else -> v.toString()
    }
}

internal fun <T> JSONObject.list(name: String, map: (JSONObject) -> T): List<T> {
    val a = optJSONArray(name) ?: return emptyList()
    return (0 until a.length()).map { map(a.getJSONObject(it)) }
}

internal fun JSONObject.str(name: String): String? = if (isNull(name)) null else optString(name).ifEmpty { null }

internal fun JSONObject.optLongOrNull(name: String): Long? = if (isNull(name) || !has(name)) null else optLong(name)

/** Количество — строкой-десятичным («12.5»), служба принимает и число. */
internal fun JSONObject.dec(name: String): BigDecimal? {
    if (isNull(name) || !has(name)) return null
    return runCatching { BigDecimal(get(name).toString()) }.getOrNull()
}
