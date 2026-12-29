package uz.signa.tsd.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.res.Configuration
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import uz.signa.tsd.R
import uz.signa.tsd.domain.QtyInput

/**
 * «Вводить количество после скана»: окно с числом 1 (выделено — первая цифра его заменяет). Enter или «Добавить» —
 * записать, «Отмена» — скан не засчитан, следующий скан — записать это число и открыть окно для нового кода ([confirm]).
 * Нажатия сначала идут слою сканера ([keys]): «сканер-клавиатура» не впечатает штрихкод в поле, а цифры человека
 * возвращаются через [type].
 */
class QtyPrompt(private val a: Activity, private val keys: (KeyEvent) -> Boolean) {
    private var dialog: AlertDialog? = null
    private var input: EditText? = null
    private var onOk: ((Long) -> Unit)? = null
    private var measured = false

    val isOpen: Boolean get() = dialog != null

    /**
     * [measured] — мерный товар: поле пустое, лишний скан не запишет «1 кг», пока вес не введён, и можно «1.5».
     * В [onOk] — количество в тысячных (Qty).
     */
    fun show(name: String, hint: String?, measured: Boolean, onCancel: () -> Unit, onOk: (Long) -> Unit) {
        close()
        this.measured = measured
        this.onOk = onOk
        val pad = (16 * a.resources.displayMetrics.density).toInt()
        val field = EditText(a).apply {
            inputType = numberType(measured)
            keyListener = android.text.method.DigitsKeyListener.getInstance(if (measured) "0123456789.," else "0123456789")
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
            textSize = 28f
            setText(if (measured) "" else "1")
            selectAll()
            setOnEditorActionListener { _, id, e -> if (id == EditorInfo.IME_ACTION_DONE && e == null) { confirm(); true } else false }
        }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad + pad / 2, pad / 2, pad + pad / 2, 0)
            if (hint != null) addView(TextView(a).apply { text = hint; setTextColor(a.getColor(R.color.ink_2)) })
            addView(field, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val d = AlertDialog.Builder(a).setTitle(name).setView(box)
            .setNegativeButton(R.string.cancel) { _, _ -> close(); onCancel() }
            .setPositiveButton(R.string.qty_add, null).create()
        d.setCanceledOnTouchOutside(false)
        d.setOnCancelListener { close(); onCancel() }
        val shownAt = SystemClock.uptimeMillis()
        d.setOnKeyListener { _, _, e ->
            when {
                keys(e) -> true
                e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    // Лишний Enter в хвосте скана (суффикс CR LF) не должен сразу подтвердить «1».
                    if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0 && e.eventTime - shownAt > TAIL_MS) confirm()
                    true
                }
                else -> false
            }
        }
        // Экранная клавиатура сама — только если у ТСД нет своих кнопок; иначе — по нажатию на поле.
        val noKeys = a.resources.configuration.keyboard == Configuration.KEYBOARD_NOKEYS
        d.window?.setSoftInputMode(if (noKeys) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog = d
        input = field
        d.show()
        field.requestFocus()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { confirm() }
    }

    /** Цифры, набранные человеком на кнопках ТСД. */
    fun type(text: String) {
        val f = input ?: return
        for (c in text) if (c in '0'..'9' || measured && (c == '.' || c == ',')) {
            val from = minOf(f.selectionStart, f.selectionEnd).coerceAtLeast(0)
            val to = maxOf(f.selectionStart, f.selectionEnd).coerceAtLeast(0)
            f.text.replace(from, to, c.toString())
        }
    }

    /** Записать введённое число; false — число неверное, окно остаётся открытым. */
    fun confirm(): Boolean {
        val f = input ?: return false
        val qty = QtyInput.parse(f.text.toString(), measured)?.takeIf { it > 0 }
        if (qty == null) { f.error = a.getString(if (measured) R.string.qty_bad else R.string.qty_bad_whole); f.selectAll(); return false }
        val ok = onOk
        close()
        ok?.invoke(qty)
        return true
    }

    fun close() {
        val d = dialog
        dialog = null
        input = null
        onOk = null
        d?.dismiss()
    }

    companion object {
        private const val TAIL_MS = 300L

        fun numberType(fraction: Boolean): Int = android.text.InputType.TYPE_CLASS_NUMBER or
            if (fraction) android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL else 0
    }
}
