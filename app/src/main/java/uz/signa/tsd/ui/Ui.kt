package uz.signa.tsd.ui

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import uz.signa.tsd.R
import uz.signa.tsd.codes.BarcodeValidator.Reasons

/** Тексты причин отказа фильтра по ключам службы (code.*): короткая причина и что делать. */
object ReasonText {
    fun title(ctx: Context, reason: String?): String = ctx.getString(
        when (reason) {
            Reasons.EMPTY -> R.string.reason_empty
            Reasons.QR -> R.string.reason_qr
            Reasons.URL -> R.string.reason_url
            Reasons.TEXT -> R.string.reason_text
            Reasons.CHECK_DIGIT -> R.string.reason_check_digit
            Reasons.LENGTH -> R.string.reason_length
            Reasons.NOT_GS1 -> R.string.reason_not_gs1
            Reasons.SSCC -> R.string.reason_sscc
            else -> R.string.reason_type
        },
    )

    fun hint(ctx: Context, reason: String?): String = ctx.getString(
        when (reason) {
            Reasons.EMPTY -> R.string.reason_empty_hint
            Reasons.QR -> R.string.reason_qr_hint
            Reasons.URL -> R.string.reason_url_hint
            Reasons.TEXT -> R.string.reason_text_hint
            Reasons.CHECK_DIGIT -> R.string.reason_check_digit_hint
            Reasons.LENGTH -> R.string.reason_length_hint
            Reasons.NOT_GS1 -> R.string.reason_not_gs1_hint
            Reasons.SSCC -> R.string.reason_sscc_hint
            else -> R.string.reason_type_hint
        },
    )
}

/** Карточка последнего скана (view_last_scan). */
class LastCard(root: View) {
    enum class Style { NEUTRAL, OK, WARN }

    private val card: View = root.findViewById(R.id.last_card)
    private val label: TextView = root.findViewById(R.id.last_label)
    private val name: TextView = root.findViewById(R.id.last_name)
    private val detail: TextView = root.findViewById(R.id.last_detail)

    fun show(style: Style, labelText: CharSequence?, nameText: CharSequence?, detailText: CharSequence?) {
        val ctx = card.context
        card.setBackgroundResource(
            when (style) {
                Style.OK -> R.drawable.card_green
                Style.WARN -> R.drawable.card_amber
                Style.NEUTRAL -> R.drawable.card_neutral
            },
        )
        label.setTextColor(ctx.getColor(when (style) { Style.OK -> R.color.green; Style.WARN -> R.color.amber; Style.NEUTRAL -> R.color.ink_2 }))
        setOrHide(label, labelText)
        setOrHide(name, nameText)
        setOrHide(detail, detailText)
    }

    private fun setOrHide(v: TextView, t: CharSequence?) {
        v.text = t
        v.visibility = if (t.isNullOrEmpty()) View.GONE else View.VISIBLE
    }
}

/** Тёмная шапка (view_header). */
class Header(a: Activity) {
    val root: View = a.findViewById(R.id.header)
    val title: TextView = a.findViewById(R.id.header_title)
    val sub: TextView = a.findViewById(R.id.header_sub)
    val back: ImageView = a.findViewById(R.id.header_back)
    val camera: ImageView = a.findViewById(R.id.header_camera)
    val more: ImageView = a.findViewById(R.id.header_more)

    fun backTo(a: Activity) {
        back.visibility = View.VISIBLE
        back.setOnClickListener { a.finish() }
    }

    /** Меню «⋮»: пункты по порядку. */
    fun menu(vararg items: Pair<Int, () -> Unit>) {
        more.setOnClickListener {
            val p = PopupMenu(more.context, more)
            items.forEachIndexed { i, (text, _) -> p.menu.add(0, i, i, text) }
            p.setOnMenuItemClickListener { mi -> items[mi.itemId].second(); true }
            p.show()
        }
    }
}

/** Длинный код для показа: GS видим (␝), середина обрезана. */
fun shortCode(s: String, max: Int = 36): String {
    val v = uz.signa.tsd.scan.Gs.visible(s, uz.signa.tsd.scan.Gs.GS_MARK)
    return if (v.length <= max) v else v.take(max - 9) + "…" + v.takeLast(8)
}
