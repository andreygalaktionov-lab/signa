package uz.signa.tsd.scan

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.core.content.ContextCompat

/** Принятый код: после [Gs.normalize] и защиты от двойного скана. format — символика от камеры (ML Kit), иначе null. */
data class ScanCode(
    val text: String,
    val aim: String?,
    val gs1: Boolean,
    val format: String?,
    val source: String,
    val t0Nanos: Long,
)

/**
 * Слой ввода сканера для экрана (порт ScanActivity пробника, но не базовый класс, а объект экрана): один динамический
 * приёмник на ВСЕ действия пресетов + «сканер-клавиатура» (экран зовёт [dispatchKeyEvent] из своего
 * dispatchKeyEvent). Оба источника сходятся в [deliver]: нормализация GS → защита от двойного скана 300 мс →
 * [Sink.onScan]. Медленные нажатия человека — [Sink.onKeys].
 * t0 скана — момент onReceive (рассылка) или время последнего нажатия (клавиатура), шкала elapsedRealtimeNanos.
 */
class ScannerInput(private val activity: Activity, private val sink: Sink) {
    interface Sink {
        fun onScan(code: ScanCode)
        fun onKeys(text: String) {}
    }

    private val handler = Handler(Looper.getMainLooper())
    private val guard = DoubleScanGuard(300)
    private var registered = false

    /** Повторы, отброшенные защитой от двойного скана (для замеров). */
    var duplicates = 0
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handleIntent(intent, SystemClock.elapsedRealtimeNanos())
        }
    }

    private val wedge = KeyboardWedge(onKeys = { sink.onKeys(it) }) { code -> onWedge(code) }

    private val tick = object : Runnable {
        override fun run() {
            wedge.tick(SystemClock.uptimeMillis())
            if (wedge.pending.isNotEmpty()) handler.postDelayed(this, wedge.options.tickMs)
        }
    }

    /** false — нажатия идут экрану как есть (поле ввода поиска). */
    var keyboardEnabled = true

    fun resume() {
        val filter = IntentFilter()
        Presets.actions().forEach(filter::addAction)
        Presets.categories().forEach(filter::addCategory)
        // Рассылку шлёт чужое приложение (служба сканера) — приёмник обязан быть экспортирован (API 33+).
        ContextCompat.registerReceiver(activity, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
        // iData iScan в режиме «Фокус» пишет только в поле ввода — переводим вывод в рассылку SCANRESULT.
        if (isIdata) sendIdataBroadcastMode()
    }

    fun pause() {
        if (registered) activity.unregisterReceiver(receiver)
        registered = false
        wedge.reset()
        handler.removeCallbacks(tick)
    }

    /** Общий вход: рассылка, клавиатура, тест-пачка. raw — как прислал источник. */
    fun deliver(raw: String, source: String, t0Nanos: Long, format: String? = null) {
        val n = Gs.normalize(raw)
        if (n.text.isEmpty() && raw.isEmpty()) return
        if (source.startsWith("intent:") || source == "keyboard") lastSource = source
        if (!guard.accept(n.text, t0Nanos / 1_000_000)) {
            duplicates++
            return
        }
        sink.onScan(ScanCode(n.text, n.aim, n.gs1, format, source, t0Nanos))
    }

    private fun handleIntent(intent: Intent, t0: Long) {
        val parsed = ScanExtras.parse(intent.action, ScanExtras.split(bundleToMap(intent.extras))) ?: return
        deliver(parsed.raw, "intent:${parsed.presetId}", t0)
    }

    private fun onWedge(c: WedgeCode) {
        // Время последнего нажатия (шкала uptime) → шкала elapsedRealtimeNanos.
        val ageMs = (SystemClock.uptimeMillis() - c.lastKeyAt).coerceAtLeast(0)
        deliver(c.raw, "keyboard", SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000)
    }

    /** true — нажатие поглощено слоем сканера; false — экран обрабатывает его сам (super.dispatchKeyEvent). */
    @Suppress("DEPRECATION") // KeyEvent.characters (ACTION_MULTIPLE) — старые сканеры шлют им строку
    fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (ScanExtras.isTrigger(event.keyCode)) {
            // Курок: автоповтор при удержании не обрабатываем; сами нажатия курка экрану не нужны.
            return event.repeatCount > 0
        }
        if (!keyboardEnabled) return false
        val now = SystemClock.uptimeMillis()
        val consumed = when (event.action) {
            KeyEvent.ACTION_DOWN -> toWedgeKey(event)?.let { wedge.key(it, event.eventTime, now) } ?: false
            KeyEvent.ACTION_MULTIPLE ->
                if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN && event.characters != null) {
                    wedge.text(event.characters, event.eventTime, now); true
                } else false
            // Отпускание знака, нажатие которого поглощено, экрану тоже не нужно.
            KeyEvent.ACTION_UP -> isWedgeChar(event)
            else -> false
        }
        if (consumed) {
            handler.removeCallbacks(tick)
            if (wedge.pending.isNotEmpty()) handler.postDelayed(tick, wedge.options.tickMs)
        }
        return consumed
    }

    private fun isWedgeChar(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || e.keyCode == KeyEvent.KEYCODE_TAB) return false
        val ch = e.getUnicodeChar(e.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
        return ch >= 0x20 && (ch and KeyCharacterMap.COMBINING_ACCENT) == 0
    }

    private fun toWedgeKey(e: KeyEvent): WedgeKey? {
        if (e.repeatCount > 0) return null
        when (e.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> return WedgeKey.Enter
            KeyEvent.KEYCODE_TAB -> return WedgeKey.Tab
            KeyEvent.KEYCODE_RIGHT_BRACKET -> if (e.isCtrlPressed && !e.isAltPressed && !e.isMetaPressed) return WedgeKey.Gs
        }
        val ch = e.getUnicodeChar(e.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
        if (ch == 0x1D) return WedgeKey.Gs
        if (ch < 0x20 || (ch and KeyCharacterMap.COMBINING_ACCENT) != 0 || e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return null
        return WedgeKey.Text(ch.toChar())
    }

    /** iData iScan: вывод сканера — рассылкой SCANRESULT (иначе в режиме «Фокус» он пишет только в поле ввода). */
    private fun sendIdataBroadcastMode() {
        activity.sendBroadcast(Intent(IdataIntents.OUTPUT).putExtra(IdataIntents.OUTPUT, IdataIntents.OUTPUT_BROADCAST))
        activity.sendBroadcast(Intent(IdataIntents.ENABLE).putExtra(IdataIntents.ENABLE, true))
    }

    private val isIdata: Boolean
        get() = listOf(Build.MANUFACTURER, Build.BRAND).any { it.orEmpty().lowercase().startsWith("idata") }

    companion object {
        /** Откуда пришёл последний скан («intent:<пресет>» или «keyboard») — для heartbeat (scanner_preset). */
        @Volatile var lastSource: String? = null

        @Suppress("DEPRECATION")
        fun bundleToMap(b: Bundle?): Map<String, Any?> {
            if (b == null) return emptyMap()
            val out = LinkedHashMap<String, Any?>()
            val keys = try { b.keySet().toList() } catch (e: RuntimeException) { return emptyMap() }
            for (k in keys) out[k] = try { b.get(k) } catch (e: RuntimeException) { null }
            return out
        }
    }
}
