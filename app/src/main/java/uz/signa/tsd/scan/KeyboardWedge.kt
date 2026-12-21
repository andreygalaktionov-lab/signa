package uz.signa.tsd.scan

/**
 * Сканер «как клавиатура»: сборка кода из нажатий. Порт пробника (uz.signa.spike.scan.KeyboardWedge, он — порт
 * VTcloud frontend/src/lib/input.ts). Чистый класс без Android — время передаётся снаружи (KeyEvent.eventTime, шкала
 * uptimeMillis).
 *
 * Конец кода — Enter, Tab или пауза (сканер без суффикса). Отличие от пробника: свободного ввода в продукте нет
 * (lite-scope.md), поэтому медленный набор человека — не код, а нажатия клавиш: они отдаются экрану через [onKeys]
 * (цифры PIN, «1»/«2» на экране операций) после паузы [WedgeOptions.pauseMs], а Enter после медленного набора
 * экрану не поглощается.
 *
 * Пороги — одно место ([WedgeOptions]):
 * - interKeyMs — пауза между знаками скана не больше этой (сканер печатает быстрее человека);
 * - pauseMs — тишина после последнего знака: код без Enter/Tab закончен (или нажатия человека отданы экрану);
 * - minLen — короче не код по паузе (одиночные нажатия);
 * - tickMs — как часто будить проверку паузы.
 */
data class WedgeOptions(
    val interKeyMs: Long = 60,
    val pauseMs: Long = 150,
    val minLen: Int = 8,
    val tickMs: Long = 50,
)

enum class WedgeEnd { ENTER, TAB, PAUSE }

/** Собранный код. [lastKeyAt] — время последнего знака (или Enter/Tab): от него считается «скан → экран». */
data class WedgeCode(val raw: String, val end: WedgeEnd, val ctrlGs: Boolean, val lastKeyAt: Long)

/** Нажатие, уже переведённое из KeyEvent: знак, Enter, Tab или GS (Ctrl+] или символ 0x1D). */
sealed interface WedgeKey {
    data class Text(val c: Char) : WedgeKey
    data object Enter : WedgeKey
    data object Tab : WedgeKey
    data object Gs : WedgeKey
}

class KeyboardWedge(
    private val opt: WedgeOptions = WedgeOptions(),
    private val onKeys: (String) -> Unit = {},
    private val emit: (WedgeCode) -> Unit,
) {
    private val buf = StringBuilder()
    private var last = 0L
    private var seen = 0L
    private var fast = true
    private var ctrlGs = false
    private val quiet = QuietCheck(opt)

    val pending: String get() = buf.toString()
    val options: WedgeOptions get() = opt

    /**
     * Нажатие (now — время события, seen — момент обработки); true — поглощено.
     * Enter/Tab при пустом буфере или после медленного набора (человек) не поглощаются — их получит экран.
     */
    fun key(k: WedgeKey, now: Long, seen: Long = now): Boolean = when (k) {
        WedgeKey.Enter, WedgeKey.Tab -> {
            if (buf.isEmpty()) false
            else if (!fast || now - last > opt.interKeyMs && buf.length < opt.minLen) {
                human()
                false
            } else {
                flush(if (k == WedgeKey.Enter) WedgeEnd.ENTER else WedgeEnd.TAB, now)
                true
            }
        }
        WedgeKey.Gs -> {
            push(Gs.GS, now, seen)
            ctrlGs = true
            true
        }
        is WedgeKey.Text -> {
            push(k.c, now, seen)
            true
        }
    }

    /** Текст целиком (KeyEvent.ACTION_MULTIPLE) — как очень быстрый набор. */
    fun text(chunk: String, now: Long, seen: Long = now) {
        for (ch in chunk) {
            when (ch) {
                '\n', '\r' -> if (buf.isNotEmpty()) flush(WedgeEnd.ENTER, now)
                '\t' -> if (buf.isNotEmpty()) flush(WedgeEnd.TAB, now)
                else -> push(ch, now, seen)
            }
        }
    }

    /** Проверка паузы (now — текущее время в той же шкале): быстрый набор нужной длины без Enter — конец кода. */
    fun tick(now: Long) {
        val at = quiet.checkedAt(now)
        if (buf.isEmpty()) return
        val idle = at - seen
        if (idle < opt.pauseMs) return
        if (isCode()) flush(WedgeEnd.PAUSE, last) else human()
    }

    fun reset() {
        buf.setLength(0)
        fast = true
        ctrlGs = false
    }

    private fun push(ch: Char, now: Long, seenAt: Long) {
        if (buf.isNotEmpty() && now - last > opt.interKeyMs) fast = false
        if (buf.isEmpty()) fast = true
        buf.append(ch)
        last = now
        seen = maxOf(now, seenAt)
    }

    private fun isCode() = fast && buf.length >= opt.minLen

    private fun human() {
        val s = buf.toString().replace(Gs.GS.toString(), "")
        reset()
        if (s.isNotEmpty()) onKeys(s)
    }

    private fun flush(end: WedgeEnd, at: Long) {
        val code = WedgeCode(buf.toString(), end, ctrlGs, at)
        reset()
        emit(code)
    }

    /**
     * До какого момента тишина после последнего знака проверена. На Android нажатия доставляются пачкой в кадре
     * (Choreographer), и проверка паузы по таймеру может прийти раньше нажатий, ждущих в очереди. Если проверка
     * опоздала (после прошлой прошло ≥ pauseMs − interKeyMs), тишина засчитывается только до прошлой проверки —
     * так занятый главный поток не режет код пополам.
     */
    private class QuietCheck(private val opt: WedgeOptions) {
        private var prev = Long.MIN_VALUE / 2

        fun checkedAt(now: Long): Long {
            val p = prev
            prev = now
            return if (now - p < opt.pauseMs - opt.interKeyMs) now else p
        }
    }
}

/** Защита от двойного скана: тот же код в течение окна (по умолчанию 300 мс) — повтор. Разные коды проходят. */
class DoubleScanGuard(private val windowMs: Long = 300) {
    private var lastCode: String? = null
    private var lastAt = Long.MIN_VALUE / 2

    fun accept(code: String, nowMs: Long): Boolean {
        if (code == lastCode && nowMs - lastAt < windowMs) return false
        lastCode = code
        lastAt = nowMs
        return true
    }
}
