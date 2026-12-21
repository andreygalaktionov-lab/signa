package uz.signa.spike.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import uz.signa.spike.metrics.Metrics
import uz.signa.spike.scan.DoubleScanGuard
import uz.signa.spike.scan.Gs
import uz.signa.spike.scan.IdataIntents
import uz.signa.spike.scan.KeyboardWedge
import uz.signa.spike.scan.ParsedScan
import uz.signa.spike.scan.Presets
import uz.signa.spike.scan.ScanExtras
import uz.signa.spike.scan.WedgeCode
import uz.signa.spike.scan.WedgeKey

/**
 * Слой ввода сканера для экрана: один динамический приёмник на ВСЕ действия пресетов + «сканер-клавиатура»
 * (dispatchKeyEvent). Оба источника сходятся в [deliver]: защита от двойного скана 300 мс → [onScan].
 * t0 скана — момент onReceive (рассылка) или время последнего нажатия (клавиатура), шкала elapsedRealtimeNanos.
 */
abstract class ScanActivity : AppCompatActivity() {
    protected val mainHandler = Handler(Looper.getMainLooper())
    private val guard = DoubleScanGuard(300)
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handleIntent(intent, SystemClock.elapsedRealtimeNanos())
        }
    }

    private val wedge = KeyboardWedge { code -> onWedge(code) }

    private val tick = object : Runnable {
        override fun run() {
            wedge.tick(SystemClock.uptimeMillis())
            if (wedge.pending.isNotEmpty()) mainHandler.postDelayed(this, wedge.options.tickMs)
        }
    }

    /** Принятый скан (уже без повторов). */
    protected abstract fun onScan(code: String, source: String, t0Nanos: Long)

    // Крючки для экрана диагностики.
    protected open fun onRawIntent(intent: Intent, extras: Map<String, Any?>, parsed: ParsedScan?) {}
    protected open fun onRawKey(e: KeyEvent) {}
    protected open fun onWedgeCode(c: WedgeCode, code: String) {}
    protected open fun onDuplicate(code: String, source: String) {}

    /** false — нажатия не собираются в код, а идут экрану как есть (например, ручной ввод в поле). */
    protected open fun keyboardWedgeEnabled(): Boolean = true

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter()
        Presets.actions().forEach(filter::addAction)
        Presets.categories().forEach(filter::addCategory)
        // Рассылку шлёт чужое приложение (служба сканера) — приёмник обязан быть экспортирован (API 33+).
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
    }

    override fun onPause() {
        if (registered) unregisterReceiver(receiver)
        registered = false
        wedge.reset()
        mainHandler.removeCallbacks(tick)
        super.onPause()
    }

    /** Общий вход: рассылка, клавиатура, тест-пачка. */
    fun deliver(code: String, source: String, t0Nanos: Long) {
        if (code.isEmpty()) return
        if (!guard.accept(code, t0Nanos / 1_000_000)) {
            Metrics.duplicates++
            onDuplicate(code, source)
            return
        }
        onScan(code, source, t0Nanos)
    }

    private fun handleIntent(intent: Intent, t0: Long) {
        val extras = bundleToMap(intent.extras)
        val parsed = ScanExtras.parse(intent.action, ScanExtras.split(extras))
        onRawIntent(intent, extras, parsed)
        if (parsed != null) deliver(Gs.normalize(parsed.raw), "intent:${parsed.presetId}/${parsed.key}", t0)
    }

    private fun onWedge(c: WedgeCode) {
        val code = Gs.normalize(c.raw)
        onWedgeCode(c, code)
        // Время последнего нажатия (шкала uptime) → шкала elapsedRealtimeNanos.
        val ageMs = (SystemClock.uptimeMillis() - c.lastKeyAt).coerceAtLeast(0)
        deliver(code, "keyboard:${c.end.name.lowercase()}", SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000)
    }

    @Suppress("DEPRECATION") // KeyEvent.characters (ACTION_MULTIPLE) — старые сканеры шлют им строку
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        onRawKey(event)
        if (ScanExtras.isTrigger(event.keyCode)) {
            // Курок: автоповтор при удержании не обрабатываем; сами нажатия курка экрану не нужны.
            if (event.repeatCount > 0) return true
            return super.dispatchKeyEvent(event)
        }
        if (!keyboardWedgeEnabled()) return super.dispatchKeyEvent(event)
        val now = SystemClock.uptimeMillis()
        val consumed = when (event.action) {
            KeyEvent.ACTION_DOWN -> toWedgeKey(event)?.let { wedge.key(it, event.eventTime, now) } ?: false
            KeyEvent.ACTION_MULTIPLE ->
                if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN && event.characters != null) {
                    wedge.text(event.characters, event.eventTime, now); true
                } else false
            else -> false
        }
        if (consumed) {
            mainHandler.removeCallbacks(tick)
            if (wedge.pending.isNotEmpty()) mainHandler.postDelayed(tick, wedge.options.tickMs)
            return true
        }
        return super.dispatchKeyEvent(event)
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
        if (ch < 0x20 || (ch and KeyCharacterMapCombining) != 0 || e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return null
        return WedgeKey.Text(ch.toChar())
    }

    /** iData iScan: перевести вывод сканера в рассылку SCANRESULT (иначе в режиме «Фокус» он пишет только в поле ввода). */
    protected fun sendIdataBroadcastMode() {
        sendBroadcast(Intent(IdataIntents.OUTPUT).putExtra(IdataIntents.OUTPUT, IdataIntents.OUTPUT_BROADCAST))
        sendBroadcast(Intent(IdataIntents.ENABLE).putExtra(IdataIntents.ENABLE, true))
    }

    protected val isIdata: Boolean
        get() = listOf(Build.MANUFACTURER, Build.BRAND).any { it.orEmpty().lowercase().startsWith("idata") }

    companion object {
        private const val KeyCharacterMapCombining = android.view.KeyCharacterMap.COMBINING_ACCENT

        @Suppress("DEPRECATION")
        fun bundleToMap(b: Bundle?): Map<String, Any?> {
            if (b == null) return emptyMap()
            val out = LinkedHashMap<String, Any?>()
            val keys = try { b.keySet().toList() } catch (e: RuntimeException) { return mapOf("<unparcel error>" to e.toString()) }
            for (k in keys) out[k] = try { b.get(k) } catch (e: RuntimeException) { "<unreadable: ${e.javaClass.simpleName}>" }
            return out
        }
    }
}

/** Отступы под системные панели (targetSdk 36: окно всегда edge-to-edge). */
fun View.padForSystemBars() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        insets
    }
}
