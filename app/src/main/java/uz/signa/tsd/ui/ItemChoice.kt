package uz.signa.tsd.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.SystemClock
import android.view.KeyEvent
import uz.signa.tsd.R
import uz.signa.tsd.domain.CatalogItem

/**
 * Штрихкод подходит нескольким товарам (ADR-0012): кладовщик выбирает, какой перед ним. Пока окно открыто, новые сканы
 * не принимаются; «Отмена» — скан не засчитан. Нажатия сначала идут слою сканера ([keys]), как в [QtyPrompt].
 */
class ItemChoice(private val a: Activity, private val keys: (KeyEvent) -> Boolean) {
    private var dialog: AlertDialog? = null

    val isOpen: Boolean get() = dialog != null

    /** [inTask] — товар есть в задании: такие подписаны (и стоят сверху — порядок задаёт вызывающий). */
    fun show(items: List<CatalogItem>, inTask: (CatalogItem) -> Boolean, onCancel: () -> Unit, onPick: (CatalogItem) -> Unit) {
        close()
        val rows = items.map { i ->
            val note = listOfNotNull(i.article.ifEmpty { i.code }.ifEmpty { null }, if (inTask(i)) a.getString(R.string.choice_in_task) else null)
            if (note.isEmpty()) i.name else i.name + "\n" + note.joinToString(" · ")
        }
        val d = AlertDialog.Builder(a).setTitle(R.string.choice_title)
            .setItems(rows.toTypedArray()) { _, n -> close(); onPick(items[n]) }
            .setNegativeButton(R.string.cancel) { _, _ -> close(); onCancel() }
            .create()
        d.setCanceledOnTouchOutside(false)
        d.setOnCancelListener { close(); onCancel() }
        val shownAt = SystemClock.uptimeMillis()
        d.setOnKeyListener { _, _, e ->
            // Лишний Enter в хвосте скана (суффикс CR LF) не должен выбрать первый товар.
            keys(e) || (e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) && e.eventTime - shownAt <= TAIL_MS
        }
        dialog = d
        d.show()
    }

    fun close() {
        val d = dialog
        dialog = null
        d?.dismiss()
    }

    private companion object {
        const val TAIL_MS = 300L
    }
}
