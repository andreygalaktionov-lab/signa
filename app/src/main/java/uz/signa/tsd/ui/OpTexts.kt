package uz.signa.tsd.ui

import uz.signa.tsd.R
import uz.signa.tsd.data.Repository

/** Тексты экранов задания: экраны у инвентаризации, отгрузки и приёмки одни, слова разные. */
internal class OpTexts(
    val title: Int,
    val tasksTitle: Int,
    val tasksEmpty: Int,
    val tasksLine: Int,
    val executors: Int,
    val finished: Int,
    val counted: Int,
    val sortTodo: Int,
    val sumBlocked: Int,
    val back: Int,
    val foreignHint: Int,
    val allDone: Int = R.string.ship_all_done,
    val over: Int = R.string.last_over,
    val overHint: Int = R.string.ship_put_back,
    val overLeft: Int = R.string.last_over_left_fmt,
    val overAllowed: Int = R.string.last_over_allowed,
    val editOver: Int = R.string.edit_over_fmt,
) {
    companion object {
        fun of(kind: String) = when (kind) {
            Repository.KIND_SHIPMENT -> OpTexts(
                R.string.op_shipment, R.string.ship_tasks_title, R.string.ship_tasks_empty, R.string.ship_tasks_line_fmt,
                R.string.ship_tasks_executors_fmt, R.string.ship_finished_title, R.string.ship_picked_fmt, R.string.ship_sort_todo,
                R.string.ship_sum_blocked, R.string.ship_back, R.string.ship_put_back,
            )
            Repository.KIND_RECEIPT -> OpTexts(
                R.string.op_receipt, R.string.rcpt_tasks_title, R.string.rcpt_tasks_empty, R.string.rcpt_tasks_line_fmt,
                R.string.rcpt_tasks_executors_fmt, R.string.rcpt_finished_title, R.string.rcpt_accepted_fmt, R.string.rcpt_sort_todo,
                R.string.rcpt_sum_blocked, R.string.rcpt_back, R.string.rcpt_put_aside,
                R.string.rcpt_all_done, R.string.rcpt_over, R.string.rcpt_put_aside, R.string.rcpt_over_left_fmt,
                R.string.rcpt_over_allowed, R.string.rcpt_edit_over_fmt,
            )
            else -> OpTexts(
                R.string.op_inventory, R.string.tasks_title, R.string.tasks_empty, R.string.tasks_line_fmt,
                R.string.tasks_executors_fmt, R.string.task_finished_title, R.string.last_counted_fmt, R.string.sort_todo,
                R.string.sum_blocked, R.string.btn_back_to_count, R.string.last_foreign_forbidden_hint,
            )
        }
    }
}
