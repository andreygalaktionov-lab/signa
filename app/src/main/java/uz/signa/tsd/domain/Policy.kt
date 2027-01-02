package uz.signa.tsd.domain

/**
 * Настройки операции из панели службы («Настройки» → «Инвентаризация: правка и расхождения»), приходят в sync base:
 * key = manual_qty / shortage / foreign, scope = op:<вид задания>, value — строка JSON. Строки нет или значение
 * незнакомое — по умолчанию (как в службе: OpSettings.Defaults).
 */
data class OpPolicy(
    /** «Ручная правка количества»: forbid / all. Прежнее значение senior читается как «по умолчанию» (ADR-0009). */
    val manualQty: String = ALL,
    /** «Недобор»: allow / forbid (запретить завершение). */
    val shortage: String = ALLOW,
    /** «Товар не из задания»: forbid / warn. */
    val foreign: String = WARN,
    /** «Перебор»: forbid — больше плана не считается и не завершается / warn. */
    val over: String = WARN,
    /** «Комментарий при завершении»: off / on. */
    val comment: String = OFF,
) {
    /** «Задать количество» — по настройке, от роли не зависит (ADR-0009). */
    val canSetQty: Boolean get() = manualQty == ALL

    // «Обнулить строку» — любому пользователю без настройки (решение владельца, этап 4b); на службе видно, кто и с какого ТСД.

    val foreignAllowed: Boolean get() = foreign != FORBID
    val overAllowed: Boolean get() = over != FORBID
    val askComment: Boolean get() = comment == ON

    companion object {
        const val FORBID = "forbid"
        const val ALL = "all"
        const val ALLOW = "allow"
        const val WARN = "warn"
        const val OFF = "off"
        const val ON = "on"

        /** По умолчанию — как в службе (OpSettings.Defaults). Отгрузка: лишнее и чужое не берём (ADR-0013); приёмка — с предупреждением (ADR-0014). */
        fun defaults(kind: String): OpPolicy = if (kind == "shipment") OpPolicy(foreign = FORBID, over = FORBID) else OpPolicy()

        /** Ключ meta для настройки операции (Repository хранит настройки sync как meta «setting:<scope>/<key>»). */
        fun metaKey(kind: String, key: String) = "op:$kind/$key"

        /**
         * Из значений sync (JSON-строка с кавычками, как пришла). Инвентаризация по умолчанию: правка — все,
         * недобор разрешён, товар не из задания — с предупреждением.
         */
        fun of(manualQty: String?, shortage: String?, foreign: String?, over: String? = null, comment: String? = null, d: OpPolicy = OpPolicy()): OpPolicy {
            return OpPolicy(
                manualQty = unquote(manualQty)?.takeIf { it in listOf(FORBID, ALL) } ?: d.manualQty,
                shortage = unquote(shortage)?.takeIf { it in listOf(ALLOW, FORBID) } ?: d.shortage,
                foreign = unquote(foreign)?.takeIf { it in listOf(FORBID, WARN) } ?: d.foreign,
                over = unquote(over)?.takeIf { it in listOf(FORBID, WARN) } ?: d.over,
                comment = unquote(comment)?.takeIf { it in listOf(OFF, ON) } ?: d.comment,
            )
        }

        private fun unquote(json: String?): String? {
            val s = json?.trim() ?: return null
            return if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s.substring(1, s.length - 1) else null
        }
    }
}

/** Вид расхождения по товару. */
enum class DiscKind { SHORTAGE, SURPLUS, FOREIGN }

/** Строка сводки расхождений: товар, план и факт в базовых единицах; lineIds — строки службы для finish. */
data class DiscLine(val itemId: Long, val kind: DiscKind, val plan: Long?, val fact: Long, val lineIds: List<Long>)

/**
 * Сводка расхождений перед завершением (один экран, кладовщик подтверждает явно). [fromService] — посчитана службой
 * (с учётом других ТСД), иначе — по данным этого ТСД. [blocked] — завершение запрещено настройкой «Недобор».
 */
data class DiscSummary(
    val lines: List<DiscLine>,
    val total: Int,
    val matched: Int,
    val blocked: Boolean,
    val fromService: Boolean,
    /** Завершить мешает лишнее (а не недобор). */
    val overBlocked: Boolean = false,
) {
    val shortage: Int get() = lines.count { it.kind == DiscKind.SHORTAGE }
    val surplus: Int get() = lines.count { it.kind == DiscKind.SURPLUS }
    val foreign: Int get() = lines.count { it.kind == DiscKind.FOREIGN }

    /** id строк службы, которые ТСД присылает в finish.confirmed_discrepancies после подтверждения. */
    val confirmedLineIds: List<Long> get() = lines.flatMap { it.lineIds }.distinct()

    companion object {
        /**
         * Сводка по строкам ТСД — без связи и только если план показан (при слепом пересчёте плана на ТСД нет: сводку
         * даёт служба). Строка, добавленная сканом, с фактом > 0 — «не из задания»; иначе факт против плана.
         */
        fun local(lines: Collection<InvLine>, policy: OpPolicy): DiscSummary {
            val out = ArrayList<DiscLine>()
            var total = 0
            for (l in lines.sortedBy { it.lineNo }) {
                val ids = listOfNotNull(l.extLineId)
                if (l.foreign) {
                    if (l.fact != 0L) out += DiscLine(l.itemId, DiscKind.FOREIGN, null, l.fact, ids)
                    continue
                }
                total++
                when {
                    l.fact < l.plan -> out += DiscLine(l.itemId, DiscKind.SHORTAGE, l.plan, l.fact, ids)
                    l.fact > l.plan -> out += DiscLine(l.itemId, DiscKind.SURPLUS, l.plan, l.fact, ids)
                }
            }
            val bad = out.count { it.kind != DiscKind.FOREIGN }
            return DiscSummary(out, total, total - bad, blocked(out, policy), fromService = false, overBlocked = overBlocked(out, policy))
        }

        fun blocked(lines: List<DiscLine>, policy: OpPolicy): Boolean =
            shortageBlocked(lines, policy) || overBlocked(lines, policy)

        private fun shortageBlocked(lines: List<DiscLine>, policy: OpPolicy) =
            policy.shortage == OpPolicy.FORBID && lines.any { it.kind == DiscKind.SHORTAGE }

        fun overBlocked(lines: List<DiscLine>, policy: OpPolicy): Boolean =
            !policy.overAllowed && !shortageBlocked(lines, policy) && lines.any { it.kind == DiscKind.SURPLUS || it.kind == DiscKind.FOREIGN && !policy.foreignAllowed }
    }
}

/** Как получить сводку при «Завершить». */
enum class SummarySource { SERVICE, LOCAL, NEED_CONNECTION }

object FinishFlow {
    /**
     * Подключён к службе и на связи — сводку считает служба (факт всех ТСД, план есть и при слепом пересчёте).
     * Без связи — по данным ТСД, если план показан; при слепом пересчёте без связи завершить нельзя: план на ТСД не
     * приходит, а сводка без плана ничего не говорит (docs/reports/stage-4b.md). Демо-режим — всегда по ТСД.
     */
    fun source(paired: Boolean, online: Boolean, showPlan: Boolean): SummarySource = when {
        !paired -> SummarySource.LOCAL
        online -> SummarySource.SERVICE
        showPlan -> SummarySource.LOCAL
        else -> SummarySource.NEED_CONNECTION
    }
}

/** Ввод количества: только число (не свободный текст), до трёх знаков после точки или запятой. */
object QtyInput {
    const val MAX_DIGITS = 7

    /**
     * 0…9 999 999 → тысячные ([Qty]); длиннее — отказ: так ловится штрихкод, введённый в поле сканером-клавиатурой.
     * [fraction] = false — товар считают поштучно, «1,5» не принимается.
     */
    fun parse(text: String, fraction: Boolean = true): Long? {
        val parts = text.trim().replace(',', '.').split('.')
        if (parts.size > 2 || (parts.size == 2 && !fraction)) return null
        val whole = parts[0]
        val frac = parts.getOrElse(1) { "0" }
        if (whole.isEmpty() || whole.length > MAX_DIGITS || frac.isEmpty() || frac.length > 3) return null
        if (!(whole + frac).all { it in '0'..'9' }) return null
        return whole.toLong() * Qty.ONE + frac.padEnd(3, '0').toLong()
    }
}
