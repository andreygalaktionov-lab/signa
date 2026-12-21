package uz.signa.spike.ui

import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import uz.signa.spike.R
import uz.signa.spike.data.DemoData
import uz.signa.spike.metrics.Metrics

/**
 * Общее для двух реализаций экрана отбора: контроллер, замер кадра, тест-пачка, открытие экрана и память.
 * Наследник рисует состояние ([render]) и сообщает нарисованный seq через [onFrameDrawn].
 */
abstract class PickActivityBase : ScanActivity(), PickController.Listener {
    abstract val uiName: String

    protected lateinit var controller: PickController
    private lateinit var probe: DrawProbe
    private lateinit var feedback: Feedback
    private var openT0 = 0L
    private var openMeasured = false

    /** Тест-пачка: номер следующего скана, -1 — не идёт. */
    protected var burstIndex = -1
        private set
    private var burstStart = 0L
    /** Номер запуска пачки: серийные номера кодов маркировки разных запусков не совпадают (иначе — дубли). */
    private var burstRun = 0L

    abstract fun render(state: PickState, change: Change?)
    abstract fun renderBurst(text: String?)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openT0 = intent.getLongExtra(EXTRA_T0, 0L)
        controller = PickController(uiName, this)
        probe = DrawProbe(uiName)
        feedback = Feedback(this)
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        controller.load()
    }

    override fun onResume() {
        super.onResume()
        if (isIdata) sendIdataBroadcastMode()
    }

    override fun onPause() {
        stopBurst()
        super.onPause()
    }

    override fun onDestroy() {
        controller.destroy()
        feedback.release()
        super.onDestroy()
    }

    override fun onScan(code: String, source: String, t0Nanos: Long) = controller.onScan(code, source, t0Nanos)

    override fun onLoaded(state: PickState) = render(state, null)

    override fun onScanApplied(state: PickState, change: Change?, pending: PendingFrame) {
        probe.add(pending)
        render(state, change)
        val last = state.last
        when {
            last?.error == true -> feedback.error()
            last?.dup == true -> feedback.warn()
            else -> feedback.ok()
        }
    }

    override fun onPersistError(e: Throwable) {
        feedback.error()
        Toast.makeText(this, getString(R.string.persist_error, e.toString()), Toast.LENGTH_LONG).show()
    }

    /** Вызывается из отрисовки: какой seq и загружены ли строки на этом кадре. */
    protected fun onFrameDrawn(seq: Long, loaded: Boolean) {
        probe.onDrawn(seq)
        if (loaded && !openMeasured) {
            openMeasured = true
            if (openT0 > 0) {
                Metrics.screenOpenMs.getOrPut(uiName) { mutableListOf() }
                    .add((SystemClock.elapsedRealtimeNanos() - openT0) / 1_000_000)
            }
            // Память — после того как экран с 300 строками нарисован.
            mainHandler.postDelayed({ Metrics.snapshotMemory(uiName) }, 500)
        }
    }

    // --- Тест-пачка: 2000 сканов по ~10 в секунду через тот же путь (deliver → база → экран) ---

    protected fun toggleBurst() {
        if (burstIndex >= 0) stopBurst() else startBurst()
    }

    private fun startBurst() {
        if (!controller.state.loaded) return
        burstIndex = 0
        burstRun = System.currentTimeMillis() / 1000
        burstStart = SystemClock.uptimeMillis()
        mainHandler.post(burstStep)
    }

    private fun stopBurst() {
        if (burstIndex < 0) return
        mainHandler.removeCallbacks(burstStep)
        val n = burstIndex
        burstIndex = -1
        val s = Metrics.latency(uiName, Metrics.MODE_BURST, Metrics.TYPE_ALL).summary()
        renderBurst(getString(R.string.burst_done, n, s?.ms(s.p95) ?: "-"))
    }

    private val burstStep = object : Runnable {
        override fun run() {
            if (burstIndex < 0) return
            if (burstIndex >= BURST_COUNT) { stopBurst(); return }
            // Строки по кругу в порядке номера: соседние коды разные, защита от повтора не срабатывает.
            // Тип кода по кругу: EAN-13, Code128, код маркировки (с новым серийным номером — не дубль).
            val lineNo = burstIndex % DemoData.LINES + 1
            val code = when (burstIndex % 3) {
                0 -> DemoData.barcode(lineNo)
                1 -> DemoData.code128(lineNo)
                else -> DemoData.marking(lineNo, DemoData.serial(burstRun, burstIndex))
            }
            deliver(code, PickController.SOURCE_BURST, SystemClock.elapsedRealtimeNanos())
            burstIndex++
            if (burstIndex % 10 == 0) renderBurst(getString(R.string.burst_progress, burstIndex, BURST_COUNT))
            // Ровный темп по расписанию, без накопления опозданий.
            mainHandler.postAtTime(this, burstStart + burstIndex * BURST_INTERVAL_MS)
        }
    }

    companion object {
        const val EXTRA_T0 = "t0"
        const val BURST_COUNT = 2000
        const val BURST_INTERVAL_MS = 100L
    }
}
