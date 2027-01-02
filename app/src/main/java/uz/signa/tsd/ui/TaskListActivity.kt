package uz.signa.tsd.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import uz.signa.tsd.R
import uz.signa.tsd.data.Repository
import uz.signa.tsd.net.ApiError
import uz.signa.tsd.net.OfflineException
import uz.signa.tsd.scan.ScanCode
import uz.signa.tsd.sync.TaskListEntry
import uz.signa.tsd.sync.TaskService
import uz.signa.tsd.sync.NetLoop
import java.math.BigDecimal

/**
 * Инвентаризации или заказы на отгрузку со службы (GET /tasks?kind=): номер, склад или клиент, статус, кто взял, прогресс. Выбор — take
 * (строки, товары и штрихкоды задания ложатся на ТСД), затем экран пересчёта; дальше счёт идёт без сети. Нет связи —
 * задания, известные ТСД (из sync и взятые раньше); открыть без сети можно только уже взятое.
 */
class TaskListActivity : BaseActivity() {
    private lateinit var list: ListView
    private lateinit var message: TextView
    private var rows: List<Row> = emptyList()
    private var busy = false
    private var pendingScan: ScanCode? = null

    private val kind by lazy { intent.getStringExtra(InventoryActivity.EXTRA_KIND) ?: Repository.KIND_INVENTORY }
    private val ship get() = kind == Repository.KIND_SHIPMENT

    private data class Row(val uuid: String, val title: String, val sub: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_tasks)
        val header = Header(this)
        applyInsets(findViewById(R.id.root), header.root, lightStatusBar = false)
        header.backTo(this)
        header.title.setText(if (ship) R.string.ship_tasks_title else R.string.tasks_title)
        header.sub.text = session?.name.orEmpty()
        list = findViewById(R.id.list)
        message = findViewById(R.id.message)
        list.setOnItemClickListener { _, _, pos, _ -> rows.getOrNull(pos)?.let { open(it.uuid) } }
        findViewById<View>(R.id.refresh).setOnClickListener { load() }
        ScanExtrasIntent.take(intent)?.let { pendingScan = it }
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    /** Скан на списке: если задание одно — открыть его со сканом; иначе скан ждёт выбора. */
    override fun onScan(code: ScanCode) {
        pendingScan = code
        if (rows.size == 1) open(rows[0].uuid)
    }

    private fun load() {
        showMessage(getString(R.string.tasks_loading))
        NetLoop.call({ api -> TaskService(api).list(kind) }) { r ->
            if (isDestroyed) return@call
            r.onSuccess { tasks ->
                render(tasks.map { Row(it.uuid, title(it.number, it.date), subOf(it)) })
                showMessage(if (tasks.isEmpty()) getString(if (ship) R.string.ship_tasks_empty else R.string.tasks_empty) else null)
            }
            r.onFailure { e ->
                repo.run({ repo.openTasks(kind) }) { lr ->
                    val local = lr.getOrDefault(emptyList()).let { l -> if (ship) l.sortedBy { it.date ?: "9999" } else l }
                    render(local.map { Row(it.uuid, title(it.number, it.date), listOf(if (ship) it.counterparty.orEmpty() else it.warehouse, statusText(it.status)).filter { s -> s.isNotEmpty() }.joinToString(" · ")) })
                    showMessage(if (e is OfflineException) getString(R.string.tasks_offline) else MessageText.of(this, e))
                }
            }
        }
    }

    private fun title(number: String, date: String?) = number + (date?.let { " · " + it.split('-').reversed().joinToString(".") } ?: "")

    private fun subOf(t: TaskListEntry): String {
        val parts = ArrayList<String>()
        (if (ship) t.counterparty else t.warehouse)?.let { parts += it }
        parts += statusText(t.status)
        parts += getString(if (ship) R.string.ship_tasks_line_fmt else R.string.tasks_line_fmt, t.lines, num(t.fact) + (t.plan?.let { " / " + num(it) } ?: ""))
        var s = parts.joinToString(" · ")
        if (t.executors.isNotEmpty()) s += "\n" + getString(if (ship) R.string.ship_tasks_executors_fmt else R.string.tasks_executors_fmt, t.executors.joinToString(", "))
        return s
    }

    private fun num(d: BigDecimal) = d.stripTrailingZeros().toPlainString()

    private fun statusText(s: String) = when (s) {
        "new" -> getString(R.string.task_status_new)
        "in_progress" -> getString(R.string.task_status_in_progress)
        "paused" -> getString(R.string.task_status_paused)
        else -> s
    }

    private fun render(r: List<Row>) {
        rows = r
        list.adapter = object : ArrayAdapter<Row>(this, android.R.layout.simple_list_item_2, android.R.id.text1, r) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                v.findViewById<TextView>(android.R.id.text1).text = r[position].title
                v.findViewById<TextView>(android.R.id.text2).text = r[position].sub
                return v
            }
        }
    }

    private fun showMessage(text: String?) {
        message.text = text
        message.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** take на службе → строки на ТСД → экран пересчёта. Без связи — только уже взятое задание. */
    private fun open(uuid: String) {
        if (busy) return
        busy = true
        showMessage(getString(R.string.tasks_taking))
        val user = session?.userUuid
        NetLoop.call({ api -> TaskService(api).take(uuid, user) }) { r ->
            r.onSuccess { full ->
                repo.run({ repo.applyTake(full) }) { lr ->
                    busy = false
                    lr.onSuccess { id -> startInventory(id) }
                    lr.onFailure { e -> showMessage(MessageText.of(this, e)) }
                }
            }
            r.onFailure { e ->
                if (e is ApiError) {
                    busy = false
                    showMessage(MessageText.of(this, e))
                    return@onFailure
                }
                repo.run({ repo.taskByUuid(uuid) }) { lr ->
                    busy = false
                    val t = lr.getOrNull()
                    if (t != null && t.taken) startInventory(t.id) else showMessage(getString(R.string.tasks_not_loaded))
                }
            }
        }
    }

    private fun startInventory(taskId: Long) {
        showMessage(null)
        val i = Intent(this, InventoryActivity::class.java).putExtra(InventoryActivity.EXTRA_TASK, taskId).putExtra(InventoryActivity.EXTRA_KIND, kind)
        pendingScan?.let { ScanExtrasIntent.put(i, it) }
        pendingScan = null
        startActivity(i)
    }
}
