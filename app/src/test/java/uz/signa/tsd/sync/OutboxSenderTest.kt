package uz.signa.tsd.sync

import uz.signa.tsd.domain.Qty
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uz.signa.tsd.net.ApiClient
import uz.signa.tsd.net.ApiError
import uz.signa.tsd.net.FakeService
import uz.signa.tsd.net.OfflineException
import uz.signa.tsd.net.SoftwareKey
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/** Очередь отправки: пачки ≤ 500 по seq, accepted_to_seq, rejected, повтор тех же байт с новым seq, завершение после сканов. */
class OutboxSenderTest {
    private class MemStore : OutboxStore {
        val events = ArrayList<OutEvent>()
        val collections = ArrayList<PendingCollection>()
        val finishes = ArrayList<PendingFinish>()
        val rejected = ArrayList<Rejection>()
        val finished = HashMap<String, String?>()
        val finishErrors = HashMap<String, ApiError>()

        override fun pendingCollections() = collections.toList()
        override fun collectionCreated(uuid: String) { collections.removeAll { it.uuid == uuid } }
        override fun pendingEvents(limit: Int) = events.sortedBy { it.seq }.take(limit)
        override fun applyBatch(sent: List<OutEvent>, acceptedToSeq: Long, rejected: List<Rejection>) {
            events.removeAll { e -> sent.any { it.uuid == e.uuid } && e.seq <= acceptedToSeq }
            this.rejected += rejected
        }
        override fun pendingFinishes() = if (events.isEmpty()) finishes.toList() else emptyList()
        override fun finishDone(task: String, status: String?, error: ApiError?) {
            finishes.removeAll { it.task == task }
            if (error == null) finished[task] = status else finishErrors[task] = error
        }
        override fun pendingCount() = events.size + finishes.size
    }

    private val task = "6f1c0d5e-0000-4000-8000-000000000002"

    private fun scans(n: Int, from: Long = 1) = (0 until n).map { i ->
        OutEvent("00000000-0000-4000-8000-%012d".format(from + i), from + i, "scan", task, "u1", "4780000005019", "ean13", null, 1_766_300_000_000L + i)
    }

    private fun api(svc: FakeService, key: SoftwareKey, seq: AtomicLong) =
        ApiClient(listOf(svc.host), FakeService.FP, "dev-1", key, { seq.incrementAndGet() })

    private fun lastSeq(body: String): Long = JSONObject(body).getJSONArray("events").let { it.getJSONObject(it.length() - 1).getLong("seq") }

    @Test
    fun sendsBatchesOfAtMost500InSeqOrder() {
        val key = SoftwareKey.generate()
        FakeService(key.publicKeySpki) { r -> 200 to "{\"accepted_to_seq\":${lastSeq(r.body)},\"rejected\":[]}" }.use { svc ->
            val store = MemStore().apply { events += scans(1203).shuffled() }
            val res = OutboxSender(api(svc, key, AtomicLong()), store, { ZoneId.of("Asia/Tashkent") }).flush()
            assertEquals(1203, res.sent)
            assertEquals(0, store.events.size)
            val sizes = svc.requests.map { JSONObject(it.body).getJSONArray("events").length() }
            assertEquals(listOf(500, 500, 203), sizes)
            assertTrue(svc.requests.all { it.signatureOk })
            val seqs = svc.requests.flatMap { r -> JSONObject(r.body).getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it).getLong("seq") } } }
            assertEquals((1L..1203L).toList(), seqs)
            // Поля события по контракту: время со смещением пояса ТСД, qty "1", code_type.
            val e = JSONObject(svc.requests[0].body).getJSONArray("events").getJSONObject(0)
            assertEquals("2025-12-21T11:53:20+05:00", e.getString("t"))
            assertEquals("1", e.getString("qty"))
            assertEquals("ean13", e.getString("code_type"))
            assertEquals(task, e.getString("task"))
        }
    }

    @Test
    fun respectsAcceptedToSeqAndContinuesFromTheRest() {
        val key = SoftwareKey.generate()
        var calls = 0
        FakeService(key.publicKeySpki) { r ->
            calls++
            val last = lastSeq(r.body)
            // Первая пачка принята наполовину (служба остановилась на 5), дальше — целиком.
            200 to "{\"accepted_to_seq\":${if (calls == 1) 5 else last},\"rejected\":[]}"
        }.use { svc ->
            val store = MemStore().apply { events += scans(10) }
            val res = OutboxSender(api(svc, key, AtomicLong()), store, batchSize = 10).flush()
            assertEquals(10, res.sent)
            assertEquals(2, svc.requests.size)
            val second = JSONObject(svc.requests[1].body).getJSONArray("events")
            assertEquals(6L, second.getJSONObject(0).getLong("seq"))
            assertEquals(5, second.length())
        }
    }

    @Test
    fun rejectedEventsLeaveQueueWithReason() {
        val key = SoftwareKey.generate()
        FakeService(key.publicKeySpki) { r ->
            val first = JSONObject(r.body).getJSONArray("events").getJSONObject(1)
            200 to JSONObject().put("accepted_to_seq", lastSeq(r.body)).put("rejected", JSONArray().put(
                JSONObject().put("uuid", first.getString("uuid")).put("seq", first.getLong("seq")).put("code", "marking_duplicate")
                    .put("message_key", "err.marking_duplicate").put("args", JSONObject().put("device", "ТСД-02")),
            )).toString()
        }.use { svc ->
            val store = MemStore().apply { events += scans(3) }
            val res = OutboxSender(api(svc, key, AtomicLong()), store).flush()
            assertEquals(1, res.rejected.size)
            val rej = store.rejected.single()
            assertEquals(2L, rej.seq)
            assertEquals("err.marking_duplicate", rej.messageKey)
            assertEquals("ТСД-02", rej.args["device"])
            assertEquals(0, store.events.size)
        }
    }

    @Test
    fun retryAfterDropSendsSameBytesWithNewRequestSeq() {
        val key = SoftwareKey.generate()
        var calls = 0
        FakeService(key.publicKeySpki) { r ->
            calls++
            if (calls == 1) throw FakeService.DropConnection()
            if (calls == 2) return@FakeService 503 to "{\"error\":{\"code\":\"starting\",\"message_key\":\"err.starting\"}}"
            200 to "{\"accepted_to_seq\":${lastSeq(r.body)},\"rejected\":[]}"
        }.use { svc ->
            val store = MemStore().apply { events += scans(4) }
            val sender = OutboxSender(api(svc, key, AtomicLong(100)), store)
            val backoff = Backoff()
            try { sender.flush(); fail() } catch (_: OfflineException) { backoff.fail() }
            assertEquals(4, store.events.size)
            try { sender.flush(); fail() } catch (e: ApiError) { assertTrue(e.retryable); backoff.fail() }
            assertEquals(4_000L, backoff.delayMs())
            val res = sender.flush()
            backoff.reset()
            assertEquals(4, res.sent)
            val bodies = svc.requests.map { it.body }
            assertEquals(1, bodies.toSet().size) // те же байты
            val seqs = svc.requests.map { it.seq!! }
            assertEquals(seqs.toSet().size, seqs.size) // seq запроса каждый раз новый
            assertTrue(seqs.zipWithNext().all { (a, b) -> b > a })
            assertEquals(0L, backoff.delayMs())
        }
    }

    @Test
    fun collectionsFirstThenScansThenFinish() {
        val key = SoftwareKey.generate()
        FakeService(key.publicKeySpki) { r ->
            when {
                r.pathAndQuery == "/api/v1/collections" -> 200 to "{\"uuid\":\"c\",\"status\":\"in_progress\"}"
                r.pathAndQuery == "/api/v1/scans" -> 200 to "{\"accepted_to_seq\":${lastSeq(r.body)},\"rejected\":[]}"
                r.pathAndQuery.endsWith("/finish") -> 200 to "{\"status\":\"finished\"}"
                else -> 404 to "{}"
            }
        }.use { svc ->
            val store = MemStore().apply {
                collections += PendingCollection(task, null, "u1")
                events += scans(2)
                finishes += PendingFinish(task, "f-uuid", "u1")
            }
            val res = OutboxSender(api(svc, key, AtomicLong()), store).flush()
            assertEquals(listOf("/api/v1/collections", "/api/v1/scans", "/api/v1/tasks/$task/finish"), svc.requests.map { it.pathAndQuery })
            assertEquals(1, res.finished)
            assertEquals("finished", store.finished[task])
            assertEquals("f-uuid", JSONObject(svc.requests[2].body).getString("uuid"))
        }
    }

    @Test
    fun finishRejectedForGoodIsNotRetried() {
        val key = SoftwareKey.generate()
        FakeService(key.publicKeySpki) { 409 to "{\"error\":{\"code\":\"task_closed\",\"message_key\":\"err.task_closed\"}}" }.use { svc ->
            val store = MemStore().apply { finishes += PendingFinish(task, "f", null) }
            OutboxSender(api(svc, key, AtomicLong()), store).flush()
            assertEquals("task_closed", store.finishErrors[task]!!.code)
            assertEquals(0, store.pendingCount())
        }
    }

    @Test
    fun undoCarriesUndoOfAndNoRaw() {
        val sender = OutboxSender(ApiClient(listOf("x:1"), "0".repeat(64), "d", SoftwareKey.generate(), { 1 }), MemStore(), { ZoneId.of("UTC") })
        val b = JSONObject(String(sender.body(listOf(OutEvent("u2", 2, "undo", task, "u1", "", null, "u1-scan", 0)))))
        val e = b.getJSONArray("events").getJSONObject(0)
        assertEquals("u1-scan", e.getString("undo_of"))
        assertTrue(!e.has("raw") && !e.has("qty"))
        assertEquals("1970-01-01T00:00:00Z", e.getString("t"))
    }

    @Test
    fun setQtyAndResetLineCarryLineItemAndQty() {
        val sender = OutboxSender(ApiClient(listOf("x:1"), "0".repeat(64), "d", SoftwareKey.generate(), { 1 }), MemStore(), { ZoneId.of("UTC") })
        val b = JSONObject(String(sender.body(listOf(
            OutEvent("e1", 1, "set_qty", task, "u1", "", null, null, 0, line = 991, item = 501, qty = 7 * Qty.ONE),
            OutEvent("e2", 2, "reset_line", task, "u1", "", null, null, 0, line = null, item = 502),
        )))).getJSONArray("events")
        val set = b.getJSONObject(0)
        assertEquals(991L, set.getLong("line"))
        assertEquals(501L, set.getLong("item"))
        assertEquals("7", set.getString("qty"))
        assertTrue(!set.has("raw") && !set.has("code_type"))
        // Строка, добавленная на ТСД: id службы нет — служба найдёт строку по товару.
        val reset = b.getJSONObject(1)
        assertTrue(!reset.has("line") && !reset.has("qty"))
        assertEquals(502L, reset.getLong("item"))
        assertEquals("u1", reset.getString("user"))
    }

    @Test
    fun finishSendsConfirmedDiscrepanciesAndReportsShortageRejection() {
        val key = SoftwareKey.generate()
        FakeService(key.publicKeySpki) { r ->
            if (JSONObject(r.body).getString("uuid") == "ok") 200 to "{\"status\":\"finished\"}"
            else 409 to "{\"error\":{\"code\":\"shortage_forbidden\",\"message_key\":\"err.shortage_forbidden\",\"args\":{\"lines\":\"2\"}}}"
        }.use { svc ->
            val other = "6f1c0d5e-0000-4000-8000-000000000003"
            val store = MemStore().apply {
                finishes += PendingFinish(task, "ok", "u1", listOf(11, 12))
                finishes += PendingFinish(other, "bad", "u1", emptyList())
            }
            val res = OutboxSender(api(svc, key, AtomicLong()), store).flush()
            val body = JSONObject(svc.requests[0].body)
            assertEquals(listOf(11L, 12L), body.getJSONArray("confirmed_discrepancies").let { a -> (0 until a.length()).map { a.getLong(it) } })
            assertEquals(0, JSONObject(svc.requests[1].body).getJSONArray("confirmed_discrepancies").length())
            assertEquals(1, res.finished)
            // Отказ в завершении — в отказах цикла (экран покажет диалог), повтора нет.
            assertEquals("shortage_forbidden", store.finishErrors[other]!!.code)
            assertEquals(listOf("shortage_forbidden"), res.rejected.map { it.code })
            assertEquals("2", res.rejected[0].args["lines"])
            assertEquals(2, svc.requests.size)
        }
    }

    @Test
    fun backoffGrowsToOneMinute() {
        val b = Backoff()
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), (1..7).map { b.fail() })
    }

    @Test
    fun scanQuantityGoesInUnitsOfTheBarcode() {
        val sender = OutboxSender(ApiClient(listOf("127.0.0.1:1"), "00", null, SoftwareKey.generate(), { 1 }), MemStore())
        val b = JSONObject(String(sender.body(listOf(OutEvent("u3", 3, "scan", task, "u1", "4780000005019", "ean13", null, 0, item = 501, units = 24 * Qty.ONE)))))
        assertEquals("24", b.getJSONArray("events").getJSONObject(0).getString("qty"))
        assertEquals(501L, b.getJSONArray("events").getJSONObject(0).getLong("item"))
    }
}
