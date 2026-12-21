package uz.signa.tsd.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import uz.signa.tsd.data.Pin
import uz.signa.tsd.net.ApiClient
import uz.signa.tsd.net.ApiError
import uz.signa.tsd.net.PairingQr
import uz.signa.tsd.net.SoftwareKey
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Сквозная проверка логики приложения против настоящей службы (тот же ApiClient / SyncEngine / TaskService /
 * OutboxSender / DeviceReporter, что на ТСД; ключ — программный вместо Android Keystore). Запускается, только если задан
 * свежий QR подключения: `SIGNA_E2E_QR="signa://pair?..." ./gradlew testDebugUnitTest --tests '*ServiceE2eTest*'`.
 * Нужна служба с хотя бы одним открытым заданием инвентаризации со штрихкодами; необязательно — пользователь с PIN из
 * SIGNA_E2E_PIN (проверяется, что его хеш с службы сверяется PIN-кодом на ТСД).
 */
class ServiceE2eTest {
    private class MemSync : SyncStore {
        val cursors = HashMap<String, String>()
        val users = HashMap<String, SUser>()
        val barcodes = HashMap<String, SBarcode>()
        val tasks = HashMap<String, STask>()
        val settings = HashMap<String, String>()
        var pages = 0
        override fun cursor(scope: String) = cursors[scope] ?: "0-0"
        override fun apply(page: SyncPage) {
            pages++
            page.users.forEach { users[it.uuid] = it }
            page.barcodes.forEach { barcodes[it.value] = it }
            page.tasks.forEach { tasks[it.uuid] = it }
            page.settings.forEach { settings[it.key] = it.valueJson }
            cursors[page.scope] = page.cursor
        }
    }

    private class MemOutbox : OutboxStore {
        val events = ArrayList<OutEvent>()
        val collections = ArrayList<PendingCollection>()
        val finishes = ArrayList<PendingFinish>()
        val rejected = ArrayList<Rejection>()
        val done = HashMap<String, String?>()
        override fun pendingCollections() = collections.toList()
        override fun collectionCreated(uuid: String) { collections.removeAll { it.uuid == uuid } }
        override fun pendingEvents(limit: Int) = events.sortedBy { it.seq }.take(limit)
        override fun applyBatch(sent: List<OutEvent>, acceptedToSeq: Long, rejected: List<Rejection>) {
            events.removeAll { it.seq <= acceptedToSeq }
            this.rejected += rejected
        }
        override fun pendingFinishes() = if (events.isEmpty()) finishes.toList() else emptyList()
        override fun finishDone(task: String, status: String?, error: ApiError?) {
            finishes.removeAll { it.task == task }
            done[task] = status ?: error?.code
        }
        override fun pendingCount() = events.size + finishes.size
    }

    @Test
    fun pairSyncCountFinishCollect() {
        val qrText = System.getenv("SIGNA_E2E_QR")
        assumeTrue("SIGNA_E2E_QR is not set — skipped", !qrText.isNullOrBlank())
        val qr = PairingQr.parse(qrText!!)!!
        val key = SoftwareKey.generate()
        val reqSeq = AtomicLong(0)
        val api = ApiClient(qr.hosts, qr.fingerprint, null, key, { reqSeq.incrementAndGet() })
        val log = StringBuilder()
        fun step(name: String, block: () -> Unit) {
            val t0 = System.nanoTime()
            block()
            log.append(String.format("%-28s %6.0f ms%n", name, (System.nanoTime() - t0) / 1e6))
        }

        // 1. Подключение.
        step("pair") { api.pair(qr.code, "JVM E2E", "test", "0.2.0") }
        assertNotNull(api.deviceUuid)

        // 2. Синхронизация base и catalog порциями.
        val sync = MemSync()
        step("sync base") { SyncEngine(api, sync, limit = 500).run("base") }
        step("sync catalog") { SyncEngine(api, sync, limit = 500).run("catalog") }
        assertTrue("no users from sync", sync.users.isNotEmpty())
        sync.users.values.filter { !it.deleted }.forEach { u -> assertTrue(u.pinHash.orEmpty().startsWith("pbkdf2\$20000\$")) }
        System.getenv("SIGNA_E2E_PIN")?.let { pin ->
            assertTrue("PIN from SIGNA_E2E_PIN does not match any synced user", sync.users.values.any { !it.deleted && Pin.verify(pin, it.pinHash.orEmpty()) })
        }
        // Повтор с тем же курсором — пусто (курсор движется).
        val again = Parse.page(api.getObject("/api/v1/sync?since=${java.net.URLEncoder.encode(sync.cursor("base"), "UTF-8")}&scope=base"))
        assertEquals(0, again.users.size + again.tasks.size)

        // 3. Задания, take.
        val tasks = TaskService(api)
        val list = tasks.list("inventory")
        assumeTrue("no open inventory tasks on the service", list.isNotEmpty())
        val entry = list.first()
        lateinit var full: FullTask
        step("take") { full = tasks.take(entry.uuid, sync.users.keys.firstOrNull()) }
        val codes = full.barcodes.filter { !it.deleted }.map { it.value }
        assumeTrue("task has no barcodes", codes.isNotEmpty())
        val before = full.lines.filter { !it.removed }.sumOf { it.fact }

        // 4. Сканы через очередь: 120 сканов, 1 отмена, повтор пачки (идемпотентность).
        val out = MemOutbox()
        val user = sync.users.keys.firstOrNull()
        val base = 1_000_000L + (System.currentTimeMillis() % 1_000_000L) * 1000
        repeat(120) { i ->
            out.events += OutEvent(UUID.randomUUID().toString(), base + i, "scan", full.uuid, user, codes[i % codes.size], null, null, System.currentTimeMillis())
        }
        val undone = out.events.first().uuid
        out.events += OutEvent(UUID.randomUUID().toString(), base + 120, "undo", full.uuid, user, "", null, undone, System.currentTimeMillis())
        val copy = out.events.toList()
        val sender = OutboxSender(api, out, batchSize = 50)
        step("flush 121 events (3 batches)") { assertEquals(121, sender.flush().sent) }
        assertEquals(0, out.rejected.size)
        // Повтор тех же событий — служба не считает дважды.
        out.events += copy
        step("resend same 121") { sender.flush() }

        val after = tasks.get(full.uuid, null)!!
        val factAfter = after.lines.filter { !it.removed }.sumOf { it.fact }
        assertTrue("fact did not grow by 119 base units: $before -> $factAfter", factAfter >= before + BigDecimal(119))

        // 5. Отмена чужого/несуществующего — отказ с message_key.
        out.events += OutEvent(UUID.randomUUID().toString(), base + 200, "undo", full.uuid, user, "", null, UUID.randomUUID().toString(), System.currentTimeMillis())
        sender.flush()
        assertEquals("err.undo_not_found", out.rejected.single().messageKey)

        // 6. Heartbeat и журнал устройства.
        val rep = DeviceReporter(api)
        step("heartbeat") { rep.heartbeat(DeviceStatus(0, "0.2.0", null, 87, "JVM E2E", "test", null), System.currentTimeMillis()) }
        assertEquals(1, rep.diagnostics(listOf(DiagEntry(System.currentTimeMillis(), "e2e", JSONObject().put("ok", true)))))

        // 7. Завершение — после того как все сканы приняты.
        out.finishes += PendingFinish(full.uuid, UUID.randomUUID().toString(), user)
        step("finish") { sender.flush() }
        assertEquals("finished", out.done[full.uuid])

        // 8. Сбор ШК: документ создаётся ТСД, неизвестный код — «Без товара», завершение.
        val col = UUID.randomUUID().toString()
        out.collections += PendingCollection(col, null, user)
        out.events += OutEvent(UUID.randomUUID().toString(), base + 300, "scan", col, user, codes[0], "ean13", null, System.currentTimeMillis())
        out.events += OutEvent(UUID.randomUUID().toString(), base + 301, "scan", col, user, "4600000000008", "ean13", null, System.currentTimeMillis())
        out.finishes += PendingFinish(col, UUID.randomUUID().toString(), user)
        step("collection create+scan+finish") { sender.flush() }
        assertEquals(1, out.rejected.size)
        assertEquals("finished", out.done[col])

        println("E2E device ${api.deviceUuid} via ${api.activeHost}, task ${full.number}: fact $before -> $factAfter\n$log")
    }
}
