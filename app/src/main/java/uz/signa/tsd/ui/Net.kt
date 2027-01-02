package uz.signa.tsd.ui

import android.content.Context
import org.json.JSONObject
import uz.signa.tsd.R
import uz.signa.tsd.net.ApiError
import uz.signa.tsd.net.OfflineException
import uz.signa.tsd.sync.NetState

/** Тексты ошибок службы по message_key (словарь ТСД; незнакомый код — общая ошибка, контракт). */
object MessageText {
    fun of(ctx: Context, code: String, key: String?, args: Map<String, String>): String {
        val k = key ?: "err.$code"
        if (k.startsWith("code.")) return ctx.getString(R.string.err_code_fmt, ReasonText.title(ctx, k))
        fun a(name: String) = args[name].orEmpty()
        return when (k) {
            "err.task_taken" -> ctx.getString(R.string.err_task_taken, a("by").ifEmpty { "—" }, a("device"))
            "err.task_closed" -> ctx.getString(R.string.err_task_closed)
            "err.task_cancelled" -> ctx.getString(R.string.err_task_cancelled)
            "err.marking_duplicate" -> ctx.getString(R.string.err_marking_duplicate, a("device"))
            "err.duplicate" -> ctx.getString(R.string.err_duplicate)
            "err.undo_not_found" -> ctx.getString(R.string.err_undo_not_found)
            "err.undo_foreign" -> ctx.getString(R.string.err_undo_foreign)
            "err.undo_invalid" -> ctx.getString(R.string.err_undo_invalid)
            "err.undo_already" -> ctx.getString(R.string.err_undo_already)
            "err.forbidden" -> ctx.getString(R.string.err_forbidden)
            "err.not_found" -> ctx.getString(R.string.err_not_found)
            "err.validation" -> ctx.getString(R.string.err_validation)
            "err.bad_signature" -> ctx.getString(R.string.err_bad_signature)
            "err.replay" -> ctx.getString(R.string.err_replay)
            "err.device_unknown" -> ctx.getString(R.string.err_device_unknown)
            "err.device_disabled" -> ctx.getString(R.string.err_device_disabled)
            "err.pairing_expired" -> ctx.getString(R.string.err_pairing_expired)
            "err.too_many" -> ctx.getString(R.string.err_too_many)
            "err.starting" -> ctx.getString(R.string.err_starting)
            "err.disk_full" -> ctx.getString(R.string.err_disk_full)
            "err.internal" -> ctx.getString(R.string.err_internal)
            "err.barcode_taken" -> ctx.getString(R.string.err_barcode_taken)
            "err.shortage_forbidden" -> ctx.getString(R.string.err_shortage_forbidden)
            "err.foreign_forbidden" -> ctx.getString(R.string.err_foreign_forbidden)
            "err.over_forbidden" -> ctx.getString(R.string.err_over_forbidden)
            "err.over_finish" -> ctx.getString(R.string.err_over_finish)
            "err.manual_qty_forbidden" -> ctx.getString(R.string.err_manual_qty_forbidden)
            else -> ctx.getString(R.string.err_general_fmt, code)
        }
    }

    fun of(ctx: Context, e: Throwable): String = when (e) {
        is ApiError -> of(ctx, e.code, e.messageKey, e.args)
        is OfflineException -> ctx.getString(R.string.pair_offline)
        else -> ctx.getString(R.string.err_general_fmt, e.javaClass.simpleName)
    }

    fun args(json: String?): Map<String, String> {
        if (json.isNullOrEmpty()) return emptyMap()
        return runCatching { val o = JSONObject(json); o.keys().asSequence().associateWith { o.optString(it) } }.getOrDefault(emptyMap())
    }
}

/** Подпись внизу экрана: «Всё отправлено / N не отправлено / нет связи». */
object NetStatusText {
    fun of(ctx: Context, s: NetState): String = when {
        s.needsPairing -> ctx.getString(R.string.net_repair)
        s.online == false -> ctx.getString(R.string.net_offline_fmt, s.unsent)
        s.unsent == 0 && s.lastError == null -> ctx.getString(R.string.net_all_sent)
        s.lastError != null && s.unsent > 0 -> ctx.getString(R.string.net_error_fmt, s.unsent, error(ctx, s.lastError))
        s.unsent == 0 -> ctx.getString(R.string.net_all_sent)
        else -> ctx.getString(R.string.net_unsent_fmt, s.unsent)
    }

    private fun error(ctx: Context, e: String): String =
        if (e.startsWith("err.") || e.startsWith("code.")) MessageText.of(ctx, e.substringAfter('.'), e, emptyMap()) else e
}
