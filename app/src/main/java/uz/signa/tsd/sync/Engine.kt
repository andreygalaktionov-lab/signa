package uz.signa.tsd.sync

import org.json.JSONArray
import org.json.JSONObject
import uz.signa.tsd.domain.DiscSummary
import uz.signa.tsd.domain.OpPolicy
import uz.signa.tsd.net.ApiClient
import uz.signa.tsd.net.ApiError
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Хранилище копии справочников. apply() сохраняет курсор вместе с данными порции (или с последней её частью). */
interface SyncStore {
    fun cursor(scope: String): String
    fun apply(page: SyncPage)
}

/**
 * Синхронизация (ADR-0006, ADR-0007 §6): потоки base и catalog со своими курсорами, порциями до has_more = false.
 * Повтор порции безопасен: строки приходят в последнем состоянии, запись — upsert.
 */
class SyncEngine(private val api: ApiClient, private val store: SyncStore, private val limit: Int = 5000) {
    /** Возвращает число полученных строк. */
    fun run(scope: String): Int {
        var rows = 0
        while (true) {
            val since = store.cursor(scope)
            val page = Parse.page(api.getObject("/api/v1/sync?since=${enc(since)}&limit=$limit&scope=$scope"))
            store.apply(page)
            rows += page.rows
            if (!page.hasMore || page.cursor == since) return rows
        }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
}

/** Задания (contracts/tsd-api-v1.md «Задания»). */
class TaskService(private val api: ApiClient) {
    fun list(kind: String): List<TaskListEntry> = Parse.taskList(api.getArray("/api/v1/tasks?kind=$kind"))

    fun take(uuid: String, user: String?): FullTask =
        Parse.fullTask(api.post("/api/v1/tasks/$uuid/take", JSONObject().putOpt("user", user)))

    fun release(uuid: String): String = api.post("/api/v1/tasks/$uuid/release", JSONObject()).optString("status")

    /** Сводка расхождений службы — после «Завершить» (план приходит и при слепом пересчёте). */
    fun discrepancies(uuid: String, policy: OpPolicy, user: String? = null): DiscSummary =
        Parse.discrepancies(api.getObject("/api/v1/tasks/$uuid/discrepancies" + (user?.let { "?user=$it" } ?: "")), policy)

    /** null — версия та же (unchanged). */
    fun get(uuid: String, version: Int?): FullTask? {
        val j = api.getObject("/api/v1/tasks/$uuid" + (version?.let { "?version=$it" } ?: ""))
        return if (j.optBoolean("unchanged")) null else Parse.fullTask(j)
    }
}

// ------------------------------------------------------------------ очередь

/** Событие журнала для отправки. [units] у скана — число единиц этого штрихкода (поле qty контракта). */
data class OutEvent(
    val uuid: String, val seq: Long, val kind: String, val task: String, val user: String?, val raw: String,
    val codeType: String?, val undoOf: String?, val timeUtcMs: Long,
    /** set_qty / reset_line: строка службы (или null — по товару item), qty — новое значение (set_qty). */
    val line: Long? = null, val item: Long? = null, val qty: Long = 0,
    val units: Long = uz.signa.tsd.domain.Qty.ONE,
)

data class Rejection(val uuid: String, val seq: Long, val code: String, val messageKey: String?, val args: Map<String, String>)

data class PendingCollection(val uuid: String, val number: String?, val user: String?)

data class PendingFinish(val task: String, val finishUuid: String, val user: String?, val confirmed: List<Long> = emptyList(), val comment: String? = null)

interface OutboxStore {
    fun pendingCollections(): List<PendingCollection>
    fun collectionCreated(uuid: String)

    /** Неотправленные события по возрастанию seq. */
    fun pendingEvents(limit: Int): List<OutEvent>

    /** Ответ на пачку: события до acceptedToSeq обработаны (приняты или отклонены) — одной транзакцией. */
    fun applyBatch(sent: List<OutEvent>, acceptedToSeq: Long, rejected: List<Rejection>)

    /** Завершения, все события которых уже обработаны службой. */
    fun pendingFinishes(): List<PendingFinish>

    /** error = null — служба приняла завершение. */
    fun finishDone(task: String, status: String?, error: ApiError?)

    fun pendingCount(): Int
}

data class FlushResult(val sent: Int, val rejected: List<Rejection>, val finished: Int)

/**
 * Отправка очереди (outbox): сначала документы «Сбор ШК», созданные на ТСД (POST /collections), затем сканы пачками до
 * 500 по возрастанию seq, затем завершения заданий, у которых всё отправлено. Ошибка сети или временная ошибка службы —
 * исключение (вызывающий повторит с паузой); пачка при повторе — те же события и те же байты, новый seq запроса.
 * Окончательно отклонённые события служба возвращает в rejected — они уходят из очереди, кладовщик видит причину.
 */
class OutboxSender(
    private val api: ApiClient,
    private val store: OutboxStore,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val batchSize: Int = MAX_BATCH,
) {
    init {
        require(batchSize in 1..MAX_BATCH)
    }

    fun flush(): FlushResult {
        for (c in store.pendingCollections()) {
            api.post("/api/v1/collections", JSONObject().put("uuid", c.uuid).putOpt("number", c.number).putOpt("user", c.user))
            store.collectionCreated(c.uuid)
        }
        var sent = 0
        val rejected = ArrayList<Rejection>()
        while (true) {
            val events = store.pendingEvents(batchSize)
            if (events.isEmpty()) break
            val reply = api.postRaw("/api/v1/scans", body(events))
            val accepted = reply.optLong("accepted_to_seq", 0)
            val rej = reply.list("rejected") { r ->
                val args = HashMap<String, String>()
                r.optJSONObject("args")?.let { a -> a.keys().forEach { k -> args[k] = a.opt(k)?.toString().orEmpty() } }
                Rejection(r.getString("uuid"), r.optLong("seq"), r.optString("code"), r.str("message_key"), args)
            }
            store.applyBatch(events, accepted, rej)
            rejected += rej
            val done = events.count { it.seq <= accepted }
            sent += done
            if (done == 0) throw IllegalStateException("service accepted nothing: accepted_to_seq=$accepted, first seq=${events.first().seq}")
        }
        var finished = 0
        for (f in store.pendingFinishes()) {
            try {
                val r = api.post("/api/v1/tasks/${f.task}/finish", JSONObject().put("uuid", f.finishUuid).putOpt("user", f.user)
                    .put("confirmed_discrepancies", JSONArray(f.confirmed)).putOpt("comment", f.comment))
                store.finishDone(f.task, r.optString("status"), null)
                finished++
            } catch (e: ApiError) {
                if (e.retryable || e.needsPairing) throw e
                // Задание закрыто другим ТСД, отменено, удалено или завершение запрещено настройкой — повтор не поможет;
                // кладовщик видит причину (диалог отказов), при запрете недобора задание снова открыто на ТСД.
                store.finishDone(f.task, null, e)
                rejected += Rejection(f.finishUuid, 0, e.code, e.messageKey, e.args)
            }
        }
        return FlushResult(sent, rejected, finished)
    }

    /** Тело пачки: события строго по возрастанию seq, uuid не повторяются. */
    fun body(events: List<OutEvent>): ByteArray {
        val arr = JSONArray()
        val z = zone()
        for (e in events) {
            val o = JSONObject().put("uuid", e.uuid).put("seq", e.seq).put("kind", e.kind).put("task", e.task).put("t", time(e.timeUtcMs, z))
            e.user?.let { o.put("user", it) }
            when (e.kind) {
                "undo" -> o.put("undo_of", e.undoOf)
                "set_qty", "reset_line" -> {
                    // Строка службы; у строки, добавленной на ТСД, id ещё нет — служба найдёт её по товару.
                    e.line?.let { o.put("line", it) }
                    e.item?.let { o.put("item", it) }
                    if (e.kind == "set_qty") o.put("qty", uz.signa.tsd.domain.Qty.text(e.qty))
                }
                else -> {
                    o.put("raw", e.raw).put("qty", uz.signa.tsd.domain.Qty.text(e.units))
                    e.codeType?.let { o.put("code_type", it) }
                    // Товар, который засчитал ТСД: решает, когда код подходит нескольким (выбрал кладовщик).
                    e.item?.let { o.put("item", it) }
                }
            }
            arr.put(o)
        }
        return JSONObject().put("events", arr).toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val MAX_BATCH = 500

        /** Время ТСД со смещением его пояса (служба хранит момент UTC и отдельно смещение). */
        fun time(utcMs: Long, zone: ZoneId): String =
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(utcMs), zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }
}

/** Пауза между неудачными попытками: 2 → 4 → … → 60 с. */
class Backoff(private val baseMs: Long = 2_000, private val maxMs: Long = 60_000) {
    var failures = 0
        private set

    fun fail(): Long {
        failures++
        return delayMs()
    }

    fun delayMs(): Long = if (failures == 0) 0 else minOf(maxMs, baseMs shl minOf(failures - 1, 16))

    fun reset() {
        failures = 0
    }
}

// ------------------------------------------------------------------ устройство

data class DeviceStatus(
    val unsent: Int, val appVersion: String, val scannerPreset: String?, val battery: Int?, val model: String,
    val android: String, val lastError: String?,
)

data class DiagEntry(val timeUtcMs: Long, val kind: String, val data: JSONObject)

/** heartbeat и журнал устройства (contracts/tsd-api-v1.md «Устройство»). */
class DeviceReporter(private val api: ApiClient, private val zone: () -> ZoneId = { ZoneId.systemDefault() }) {
    /** Возвращает расхождение часов (служба − ТСД), мс. */
    fun heartbeat(s: DeviceStatus, nowUtcMs: Long): Long {
        val z = zone()
        val body = JSONObject()
            .put("unsent", s.unsent).put("app_version", s.appVersion).putOpt("scanner_preset", s.scannerPreset).putOpt("battery", s.battery)
            .put("model", s.model).put("android", s.android).put("t", OutboxSender.time(nowUtcMs, z)).put("tz", tz(z, nowUtcMs))
            .putOpt("last_error", s.lastError)
        return api.post("/api/v1/device/heartbeat", body).optLong("clock_skew_ms")
    }

    fun diagnostics(entries: List<DiagEntry>): Int {
        if (entries.isEmpty()) return 0
        val arr = JSONArray()
        val z = zone()
        for (e in entries.take(100)) arr.put(JSONObject().put("t", OutboxSender.time(e.timeUtcMs, z)).put("kind", e.kind).put("data", e.data))
        return api.post("/api/v1/device/diagnostics", JSONObject().put("entries", arr)).optInt("accepted")
    }

    companion object {
        /** «Europe/Moscow +03:00» — пояс ТСД, как его видит панель (предупреждение о поясе, отличном от склада). */
        fun tz(z: ZoneId, nowUtcMs: Long): String = z.id + " " + z.rules.getOffset(Instant.ofEpochMilli(nowUtcMs)).id.let { if (it == "Z") "+00:00" else it }
    }
}
