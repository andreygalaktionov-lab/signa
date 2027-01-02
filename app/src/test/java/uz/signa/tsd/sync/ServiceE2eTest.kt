package uz.signa.tsd.sync

import uz.signa.tsd.domain.Qty
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import uz.signa.tsd.data.Pin
import uz.signa.tsd.domain.OpPolicy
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
            page.settings.filter { it.scope == "global" || it.scope == "op:inventory" }.forEach { settings[it.key] = it.valueJson }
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

    /** Настройка операции через панель службы (как владелец в «Настройках»). */
    private fun panelOp(panel: String, manualQty: String, shortage: String, foreign: String) {
        val c = java.net.URL("$panel/settings/op").openConnection() as java.net.HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        System.getenv("SIGNA_E2E_PANEL_COOKIE")?.let { c.setRequestProperty("Cookie", it) } // панель закрыта паролем (ADR-0011)
        c.outputStream.use { it.write("kind=inventory&manual_qty=$manualQty&shortage=$shortage&foreign=$foreign".toByteArray()) }
        assertEquals(200, c.responseCode)
        c.inputStream.use { it.readBytes() }
    }

    /**
     * Этап 4b против настоящей службы: обнуление строки и «Задать количество» любым пользователем, отказ при настройке
     * «запрещена» (ADR-0009); сводка расхождений (план и при слепом пересчёте); завершение при «Недобор: разрешить»
     * и при «Недобор: запретить» (отказ shortage_forbidden → правка → завершение). Нужны: свежий QR
     * (SIGNA_E2E_QR_4B), адрес панели (SIGNA_E2E_PANEL, например http://127.0.0.1:7080), PIN кладовщика (SIGNA_E2E_PIN),
     * два открытых задания инвентаризации с планом.
     */
    @Test
    fun stage4bEditsSummaryAndFinishModes() {
        val qrText = System.getenv("SIGNA_E2E_QR_4B")
        val panel = System.getenv("SIGNA_E2E_PANEL")
        assumeTrue("SIGNA_E2E_QR_4B / SIGNA_E2E_PANEL are not set — skipped", !qrText.isNullOrBlank() && !panel.isNullOrBlank())
        val qr = PairingQr.parse(qrText!!)!!
        val api = ApiClient(qr.hosts, qr.fingerprint, null, SoftwareKey.generate(), { reqSeq4b.incrementAndGet() })
        val log = StringBuilder()
        fun <T> step(name: String, block: () -> T): T {
            val t0 = System.nanoTime()
            val r = block()
            log.append(String.format("%-36s %6.0f ms%n", name, (System.nanoTime() - t0) / 1e6))
            return r
        }
        step("pair") { api.pair(qr.code, "JVM E2E 4b", "test", "0.4.0") }
        panelOp(panel!!, "forbid", "allow", "warn")
        val sync = MemSync()
        step("sync base") { SyncEngine(api, sync, limit = 500).run("base") }
        val users = sync.users.values.filter { !it.deleted }
        val picker = users.single { Pin.verify(System.getenv("SIGNA_E2E_PIN")!!, it.pinHash.orEmpty()) }
        assertEquals("picker", picker.role)
        val policy = OpPolicy.of(sync.settings["manual_qty"], sync.settings["shortage"], sync.settings["foreign"])
        assertFalse(policy.canSetQty) // «запрещена» — действия на ТСД нет

        val tasks = TaskService(api)
        val open = tasks.list("inventory")
        assumeTrue("need two open inventory tasks", open.size >= 2)
        val out = MemOutbox()
        val sender = OutboxSender(api, out)
        var seq = 5_000_000L + (System.currentTimeMillis() % 1_000_000L) * 1000
        fun ev(kind: String, task: String, user: String, raw: String = "", line: Long? = null, item: Long? = null, qty: Long = 0) {
            out.events += OutEvent(UUID.randomUUID().toString(), ++seq, kind, task, user, raw, if (kind == "scan") "ean13" else null, null,
                System.currentTimeMillis(), line, item, qty)
        }

        // --- Задание 1: «Недобор: разрешить».
        val t1 = step("take #1") { tasks.take(open[0].uuid, picker.uuid) }
        val l1 = t1.itemLines().filter { it.editable }
        assumeTrue("task #1 needs two lines in base units", l1.size >= 2)
        val code1 = t1.barcodes.first { it.item == l1[0].item && it.pkg == null }.value
        ev("scan", t1.uuid, picker.uuid, code1)
        ev("scan", t1.uuid, picker.uuid, code1)
        ev("set_qty", t1.uuid, picker.uuid, line = l1[0].lineId, item = l1[0].item, qty = 9 * Qty.ONE) // запрещено настройкой — отказ
        step("flush forbidden set_qty") { sender.flush() }
        panelOp(panel, "all", "allow", "warn")
        ev("set_qty", t1.uuid, picker.uuid, line = l1[0].lineId, item = l1[0].item, qty = 5500) // 5,5: дробное доходит до службы и обратно
        ev("reset_line", t1.uuid, picker.uuid, line = l1[1].lineId, item = l1[1].item) // обнулить — любой
        step("flush scans+edits #1") { sender.flush() }
        assertEquals(listOf("forbidden"), out.rejected.map { it.code })
        val f1 = tasks.get(t1.uuid, null)!!.itemLines().associateBy { it.item }
        assertEquals(5500L, f1[l1[0].item]!!.fact)
        assertEquals(0 * Qty.ONE, f1[l1[1].item]!!.fact)
        val s1 = step("summary #1") { tasks.discrepancies(t1.uuid, policy, picker.uuid) }
        assertTrue(s1.fromService && !s1.blocked)
        assertTrue("task #1 must have a shortage", s1.shortage > 0)
        out.finishes += PendingFinish(t1.uuid, UUID.randomUUID().toString(), picker.uuid, s1.confirmedLineIds)
        step("finish #1 (allow)") { sender.flush() }
        assertEquals("finished", out.done[t1.uuid])

        // --- Задание 2: «Недобор: запретить».
        panelOp(panel, "all", "forbid", "warn")
        step("sync base (setting changed)") { SyncEngine(api, sync, limit = 500).run("base") }
        val policy2 = OpPolicy.of(sync.settings["manual_qty"], sync.settings["shortage"], sync.settings["foreign"])
        assertEquals("forbid", policy2.shortage)
        val t2 = step("take #2") { tasks.take(open[1].uuid, picker.uuid) }
        val s2 = step("summary #2") { tasks.discrepancies(t2.uuid, policy2, picker.uuid) }
        assumeTrue("task #2 must have a shortage", s2.shortage > 0)
        assertTrue(s2.blocked)
        // ТСД при blocked завершение не предлагает; служба тоже отказывает, если запрос всё же пришёл.
        out.finishes += PendingFinish(t2.uuid, UUID.randomUUID().toString(), picker.uuid, s2.confirmedLineIds)
        step("finish #2 (forbid, rejected)") { sender.flush() }
        assertEquals("shortage_forbidden", out.done[t2.uuid])
        // Кладовщик задаёт количество по строкам с недостачей = план → завершение проходит.
        for (d in s2.lines.filter { it.kind == uz.signa.tsd.domain.DiscKind.SHORTAGE }) {
            ev("set_qty", t2.uuid, picker.uuid, line = d.lineIds.single(), item = d.itemId, qty = d.plan!!)
        }
        step("flush set_qty #2") { sender.flush() }
        val s2b = tasks.discrepancies(t2.uuid, policy2, picker.uuid)
        assertFalse(s2b.blocked)
        assertEquals(0, s2b.shortage)
        out.finishes += PendingFinish(t2.uuid, UUID.randomUUID().toString(), picker.uuid, s2b.confirmedLineIds)
        step("finish #2 (forbid, no shortage)") { sender.flush() }
        assertEquals("finished", out.done[t2.uuid])

        panelOp(panel, "all", "allow", "warn")
        println("E2E 4b device ${api.deviceUuid}: tasks ${t1.number}, ${t2.number}\n$log")
    }

    private val reqSeq4b = AtomicLong(0)

    /**
     * Отгрузка (ADR-0013): заказ пришёл из «1С» (SIGNA_E2E_SHIPMENT — номер; 24 шт, есть короб × 12), считает настоящий
     * счётчик ТСД, лишнее отклоняет и ТСД, и служба, неполный заказ завершается с комментарием.
     */
    @Test
    fun shipmentFromOneC() {
        val qrText = System.getenv("SIGNA_E2E_QR_SHIP")
        val number = System.getenv("SIGNA_E2E_SHIPMENT")
        assumeTrue("SIGNA_E2E_QR_SHIP / SIGNA_E2E_SHIPMENT are not set — skipped", !qrText.isNullOrBlank() && !number.isNullOrBlank())
        val qr = PairingQr.parse(qrText!!)!!
        val reqSeq = AtomicLong(0)
        val api = ApiClient(qr.hosts, qr.fingerprint, null, SoftwareKey.generate(), { reqSeq.incrementAndGet() })
        api.pair(qr.code, "JVM E2E ship", "test", "0.8.0")
        val sync = MemSync()
        SyncEngine(api, sync).run("base")
        val user = sync.users.values.first { !it.deleted }.uuid
        val tasks = TaskService(api)
        val entry = tasks.list("shipment").single { it.number == number }
        assertEquals("E2E Клиент", entry.counterparty)
        assertFalse(entry.multi)
        assertEquals("shipment", sync.tasks[entry.uuid]!!.kind)
        val full = tasks.take(entry.uuid, user)
        assertTrue(full.showPlan)

        val policy = OpPolicy.defaults("shipment")
        val items = full.items.map { uz.signa.tsd.domain.CatalogItem(it.id, it.code, it.article, it.name, it.usesMarking, "") }
        val factor = full.packages.associate { it.id to it.factor }
        val catalog = uz.signa.tsd.domain.Catalog(items, full.barcodes.associate { it.value to it.item },
            full.barcodes.mapNotNull { b -> b.pkg?.let { b.value to factor[it]!! } }.toMap())
        val line = full.itemLines().single()
        val counter = uz.signa.tsd.domain.InventoryCounter(
            listOf(uz.signa.tsd.domain.InvLine(line.item, "", "", "", 1, line.plan, line.fact, false, line.lineId)), catalog,
            foreignAllowed = policy.foreignAllowed, overAllowed = policy.overAllowed)
        val box = full.barcodes.single { it.pkg != null }.value
        val piece = full.barcodes.single { it.pkg == null }.value

        val out = MemOutbox()
        val sender = OutboxSender(api, out)
        var seq = 9_000_000L
        fun send(raw: String) { out.events += OutEvent(UUID.randomUUID().toString(), ++seq, "scan", full.uuid, user, raw, "ean13", null, System.currentTimeMillis()) }
        /** Скан на ТСД: засчитан — уходит на службу. */
        fun scan(raw: String): Boolean {
            val d = counter.decide(uz.signa.tsd.codes.BarcodeValidator.check(raw), UUID.randomUUID().toString())
            counter.commit(d)
            return (d is uz.signa.tsd.domain.InvDecision.Count).also { if (it) send(raw) }
        }
        assertTrue(scan(box))
        assertTrue(scan(piece))
        assertFalse("second box does not fit: 13 + 12 > 24", scan(box))
        sender.flush()
        assertEquals(0, out.rejected.size)
        fun fact() = tasks.get(full.uuid, null)!!.itemLines().single().fact
        assertEquals(counter.line(line.item)!!.fact, fact())
        assertEquals(13 * Qty.ONE, fact())
        send(box) // старое приложение или ошибка ТСД: предел держит и служба
        sender.flush()
        assertEquals(listOf("over_forbidden"), out.rejected.map { it.code })
        assertEquals(13 * Qty.ONE, fact())

        val s = tasks.discrepancies(full.uuid, policy, user)
        assertEquals(1, s.shortage)
        assertFalse(s.blocked)
        out.finishes += PendingFinish(full.uuid, UUID.randomUUID().toString(), user, s.confirmedLineIds, "Нет на полке")
        sender.flush()
        assertEquals("finished", out.done[full.uuid])
    }

    /** Приёмка (ADR-0014): документ на 10 шт, короб × 12 и товар не из документа принимаются, приёмка завершается. */
    @Test
    fun receiptFromOneC() {
        val qrText = System.getenv("SIGNA_E2E_QR_RCPT")
        val number = System.getenv("SIGNA_E2E_RECEIPT")
        assumeTrue("SIGNA_E2E_QR_RCPT / SIGNA_E2E_RECEIPT are not set — skipped", !qrText.isNullOrBlank() && !number.isNullOrBlank())
        val qr = PairingQr.parse(qrText!!)!!
        val reqSeq = AtomicLong(0)
        val api = ApiClient(qr.hosts, qr.fingerprint, null, SoftwareKey.generate(), { reqSeq.incrementAndGet() })
        api.pair(qr.code, "JVM E2E rcpt", "test", "0.9.0")
        val sync = MemSync()
        SyncEngine(api, sync).run("base")
        val user = sync.users.values.first { !it.deleted }.uuid
        val tasks = TaskService(api)
        val entry = tasks.list("receipt").single { it.number == number }
        assertEquals("E2E Поставщик", entry.counterparty)
        val full = tasks.take(entry.uuid, user)
        assertTrue(full.showPlan)
        val out = MemOutbox()
        val sender = OutboxSender(api, out)
        listOf(full.barcodes.single { it.pkg != null }.value, System.getenv("SIGNA_E2E_EXTRA")!!).forEachIndexed { i, raw ->
            out.events += OutEvent(UUID.randomUUID().toString(), 9_500_000L + i, "scan", full.uuid, user, raw, "ean13", null, System.currentTimeMillis())
        }
        sender.flush()
        assertEquals(0, out.rejected.size)
        val s = tasks.discrepancies(full.uuid, OpPolicy.defaults("receipt"), user)
        assertEquals(1, s.surplus)
        assertEquals(1, s.foreign)
        assertFalse(s.blocked)
        out.finishes += PendingFinish(full.uuid, UUID.randomUUID().toString(), user, s.confirmedLineIds)
        sender.flush()
        assertEquals("finished", out.done[full.uuid])
    }
}
