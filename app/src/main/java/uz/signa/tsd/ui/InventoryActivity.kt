package uz.signa.tsd.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import uz.signa.tsd.R
import uz.signa.tsd.codes.CodeKind
import uz.signa.tsd.data.InventoryData
import uz.signa.tsd.data.Repository
import uz.signa.tsd.data.TaskEntity
import uz.signa.tsd.domain.CodeInput
import uz.signa.tsd.domain.Ids
import uz.signa.tsd.domain.InvDecision
import uz.signa.tsd.domain.InvLine
import uz.signa.tsd.domain.InventoryCounter
import uz.signa.tsd.metrics.DrawProbe
import uz.signa.tsd.metrics.Metrics
import uz.signa.tsd.metrics.PendingFrame
import uz.signa.tsd.scan.Gs
import uz.signa.tsd.scan.ScanCode
import uz.signa.tsd.sync.NetLoop
import uz.signa.tsd.sync.TaskService

/**
 * Макет 3: документ инвентаризации. Скан: фильтр кодов → решение в памяти (InventoryCounter) → запись события и факта
 * одной транзакцией (поток signa-db) → экран → звук. Сканы до загрузки задания ждут в очереди (не теряются).
 */
class InventoryActivity : BaseActivity() {
    private lateinit var header: Header
    private lateinit var last: LastCard
    private lateinit var list: RecyclerView
    private lateinit var sortView: TextView
    private val adapter = LineAdapter()
    private lateinit var feedback: Feedback
    private val probe = DrawProbe(SCREEN)
    private val main = Handler(Looper.getMainLooper())

    private var counter: InventoryCounter? = null
    private var task: TaskEntity? = null
    private val early = ArrayList<ScanCode>()
    private var currentItem: Long? = null
    private var sort = Sort.PLAN
    /** seq последнего события, чей результат уже выведен на экран (для DrawProbe). */
    private var renderedSeq = 0L
    private var burstLeft = 0
    private var burstTotal = 0
    private var burstRun = 0L

    private val drawListener = ViewTreeObserver.OnDrawListener { probe.onDrawn(renderedSeq) }

    private val camera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data ?: return@registerForActivityResult
        if (r.resultCode != RESULT_OK) return@registerForActivityResult
        val codes = CameraActivity.codes(data)
        if (codes.isNotEmpty()) handleBatch(codes)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_inventory)
        header = Header(this)
        applyInsets(findViewById(R.id.root), header.root, lightStatusBar = false)
        header.backTo(this)
        header.title.setText(R.string.op_inventory)
        val menu = mutableListOf<Pair<Int, () -> Unit>>(
            R.string.cam_title to { openCamera() },
            R.string.menu_undo to { undo() },
        )
        if (paired) menu += R.string.menu_release to { release() }
        menu += R.string.menu_text_size to { showTextSizeDialog() }
        menu += R.string.menu_debug to { startActivity(Intent(this, DebugActivity::class.java)) }
        header.menu(*menu.toTypedArray())
        feedback = Feedback(this)
        last = LastCard(findViewById(R.id.root))
        last.show(LastCard.Style.NEUTRAL, null, getString(R.string.last_empty), getString(R.string.last_empty_hint))
        findViewById<TextView>(R.id.stat1_label).setText(R.string.stat_positions)
        findViewById<TextView>(R.id.stat2_label).setText(R.string.stat_pieces)
        findViewById<TextView>(R.id.stat3_label).setText(R.string.stat_no_item)
        list = findViewById(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.itemAnimator = null // строки меняются на месте: без анимации кадр дешевле
        list.addItemDecoration(androidx.recyclerview.widget.DividerItemDecoration(this, RecyclerView.VERTICAL).apply {
            setDrawable(getDrawable(R.drawable.divider)!!)
        })
        sortView = findViewById(R.id.sort)
        sortView.setOnClickListener { sort = Sort.entries[(sort.ordinal + 1) % Sort.entries.size]; renderList(); renderSort() }
        renderSort()
        findViewById<View>(R.id.find).setOnClickListener { showFind() }
        findViewById<View>(R.id.finish).setOnClickListener { confirmFinish() }
        ScanExtrasIntent.take(intent)?.let { early += it }
        burstTotal = intent.getIntExtra(EXTRA_BURST, 0)
        intent.removeExtra(EXTRA_BURST)
        window.decorView.viewTreeObserver.addOnDrawListener(drawListener)
        load()
    }

    override fun onDestroy() {
        window.decorView.viewTreeObserver.let { if (it.isAlive) it.removeOnDrawListener(drawListener) }
        main.removeCallbacksAndMessages(null)
        if (::feedback.isInitialized) feedback.release()
        super.onDestroy()
    }

    private fun load() {
        val taskId = intent.getLongExtra(EXTRA_TASK, 0L)
        val demo = !paired
        repo.run({
            if (demo) repo.ensureSeeded()
            if (Metrics.dbInfo == null) Metrics.dbInfo = repo.pragmas()
            val t = (if (taskId != 0L) repo.task(taskId) else if (demo) repo.inventoryTask() else null) ?: error("no inventory task")
            if (t.status == Repository.STATUS_FINISHED || t.finishState != 0) Pair(t, null) else Pair(t, repo.loadInventory(t.id))
        }) { r ->
            val (t, data) = r.getOrElse { e -> Toast.makeText(this, e.toString(), Toast.LENGTH_LONG).show(); finish(); return@run }
            task = t
            header.sub.text = "${t.number} · ${t.warehouse}"
            if (data == null) {
                if (paired) { Toast.makeText(this, R.string.task_finished_title, Toast.LENGTH_LONG).show(); finish() } else showFinishedDialog()
                return@run
            }
            applyLoaded(data)
        }
    }

    /** Служба отклонила сканы: факт на ТСД уже откатан — перечитать строки. */
    override fun onRejected() {
        if (counter != null) load()
    }

    private fun applyLoaded(data: InventoryData) {
        counter = InventoryCounter(data.lines, data.catalog, data.marks, data.undo, data.unknown)
        adapter.showPlan = data.task.showPlan
        findViewById<TextView>(R.id.fact_header).setText(if (data.task.showPlan) R.string.list_fact_plan else R.string.list_fact)
        renderStats()
        renderList()
        val pending = ArrayList(early)
        early.clear()
        pending.forEach { handleScan(it) }
        if (burstTotal > 0) startBurst()
    }

    override fun onScan(code: ScanCode) = handleScan(code)

    private fun handleScan(code: ScanCode) {
        val c = counter ?: run { early += code; return }
        val t = task ?: return
        val user = session?.userUuid ?: return
        val check = CodeInput.check(code)
        val d = c.decide(check, Ids.uuid())
        val draft = c.draft(d, code.text, code.source, System.currentTimeMillis(), SystemClock.elapsedRealtime(), CodeInput.wireType(code))
        val mode = modeOf(code.source)
        val type = typeOf(code, check.kind, check.ok)
        repo.run({ repo.persist(t.id, user, listOf(draft)) }) { r ->
            if (isDestroyed) return@run
            r.onFailure { e ->
                c.rollback(d)
                Metrics.persistErrors++
                last.show(LastCard.Style.WARN, null, getString(R.string.persist_error_fmt, e.javaClass.simpleName), null)
                feedback.error()
            }
            r.onSuccess { p ->
                Metrics.persist(SCREEN, mode, type).add(p.nanos)
                Metrics.persist(SCREEN, mode, Metrics.TYPE_ALL).add(p.nanos)
                val line = c.commit(d)
                showDecision(d, line)
                renderStats()
                updateRow(line)
                renderedSeq = p.seqs.last()
                probe.add(PendingFrame(renderedSeq, code.t0Nanos, mode, type))
                beep(d)
                if (draft.syncable) NetLoop.kick() // сеть — потом и на своём потоке, не на пути скана
            }
        }
    }

    /** Пачка с камеры: решения по порядку, запись — одной транзакцией. */
    private fun handleBatch(codes: List<ScanCode>) {
        val c = counter ?: run { early += codes; return }
        val t = task ?: return
        val user = session?.userUuid ?: return
        val now = System.currentTimeMillis()
        val el = SystemClock.elapsedRealtime()
        val decisions = codes.map { code -> c.decide(CodeInput.check(code), Ids.uuid()) to code }
        val drafts = decisions.map { (d, code) -> c.draft(d, code.text, code.source, now, el, CodeInput.wireType(code)) }
        repo.run({ repo.persist(t.id, user, drafts) }) { r ->
            if (isDestroyed) return@run
            r.onFailure { e ->
                decisions.forEach { c.rollback(it.first) }
                Metrics.persistErrors++
                last.show(LastCard.Style.WARN, null, getString(R.string.persist_error_fmt, e.javaClass.simpleName), null)
                feedback.error()
            }
            r.onSuccess { p ->
                var lastLine: InvLine? = null
                var lastDecision: InvDecision? = null
                for ((d, _) in decisions) {
                    val line = c.commit(d)
                    if (line != null) lastLine = line
                    lastDecision = d
                }
                val counted = decisions.count { it.first is InvDecision.Count }
                if (lastLine != null && counted > 0) {
                    currentItem = lastLine.itemId
                    last.show(LastCard.Style.OK, getString(R.string.last_accepted_fmt, counted), lastLine.name, countedText(lastLine))
                } else lastDecision?.let { showDecision(it, null) }
                renderStats()
                renderList()
                renderedSeq = p.seqs.last()
                feedback.ok()
                NetLoop.kick()
            }
        }
    }

    private fun showDecision(d: InvDecision, line: InvLine?) {
        when (d) {
            is InvDecision.Count -> {
                currentItem = d.item.id
                val l = line ?: return
                last.show(
                    LastCard.Style.OK,
                    getString(R.string.last_accepted_fmt, d.qty) + if (!d.inTask) " · " + getString(R.string.last_foreign) else "",
                    l.name, countedText(l),
                )
            }
            is InvDecision.DuplicateMark -> {
                Metrics.markDuplicates++
                currentItem = d.item.id
                last.show(LastCard.Style.WARN, getString(R.string.last_dup), d.item.name, getString(R.string.last_dup_hint))
            }
            is InvDecision.NotFound -> {
                Metrics.notFound++
                last.show(LastCard.Style.WARN, getString(R.string.last_not_found), shortCode(d.check.value ?: ""), getString(R.string.last_not_found_hint))
            }
            is InvDecision.Rejected -> {
                Metrics.rejected++
                last.show(LastCard.Style.WARN, null, getString(R.string.last_rejected_fmt, ReasonText.title(this, d.check.reason)), ReasonText.hint(this, d.check.reason))
            }
        }
    }

    private fun countedText(l: InvLine): String =
        if (adapter.showPlan) getString(R.string.last_counted_fmt, l.fact, l.plan) else getString(R.string.last_counted_noplan_fmt, l.fact)

    private fun beep(d: InvDecision) = when (d) {
        is InvDecision.Count -> feedback.ok()
        is InvDecision.DuplicateMark -> feedback.warn()
        else -> feedback.error()
    }

    private fun renderStats() {
        val c = counter ?: return
        val root = findViewById<View>(R.id.root)
        root.findViewById<TextView>(R.id.stat1_value).text = "${c.positionsCounted}/${c.positionsTotal}"
        root.findViewById<ProgressBar>(R.id.stat1_progress).progress =
            if (c.positionsTotal == 0) 0 else c.positionsCounted * 1000 / c.positionsTotal
        root.findViewById<TextView>(R.id.stat2_value).text = c.pieces.toString()
        root.findViewById<TextView>(R.id.stat3_value).text = c.unknownCount.toString()
    }

    private fun renderSort() {
        sortView.text = getString(R.string.list_item_fmt, getString(when (sort) { Sort.PLAN -> R.string.sort_plan; Sort.NAME -> R.string.sort_name; Sort.TODO -> R.string.sort_todo }))
    }

    private fun sorted(lines: Collection<InvLine>): List<InvLine> = when (sort) {
        Sort.PLAN -> lines.sortedBy { it.lineNo }
        Sort.NAME -> lines.sortedBy { it.name }
        Sort.TODO -> lines.sortedWith(compareBy<InvLine> { it.fact >= it.plan && it.plan > 0 || it.foreign }.thenBy { it.lineNo })
    }

    private fun renderList() {
        val c = counter ?: return
        adapter.current = currentItem
        adapter.submit(sorted(c.lines))
        scrollToCurrent()
    }

    /** Изменилась одна строка: если порядок тот же — перерисовать только её и прежнюю текущую. */
    private fun updateRow(line: InvLine?) {
        val c = counter ?: return
        val prev = adapter.current
        adapter.current = currentItem
        val newList = sorted(c.lines)
        if (line != null && adapter.sameOrder(newList)) {
            adapter.replace(newList)
            adapter.indexOf(line.itemId).takeIf { it >= 0 }?.let { adapter.notifyItemChanged(it) }
            if (prev != null && prev != line.itemId) adapter.indexOf(prev).takeIf { it >= 0 }?.let { adapter.notifyItemChanged(it) }
        } else {
            adapter.submit(newList)
        }
        scrollToCurrent()
    }

    private fun scrollToCurrent() {
        val id = currentItem ?: return
        val pos = adapter.indexOf(id)
        if (pos < 0) return
        val lm = list.layoutManager as LinearLayoutManager
        val first = lm.findFirstCompletelyVisibleItemPosition()
        val lastPos = lm.findLastCompletelyVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || pos < first || pos > lastPos) lm.scrollToPositionWithOffset(pos, list.height / 3)
    }

    private fun undo() {
        val c = counter ?: return
        val t = task ?: return
        val user = session?.userUuid ?: return
        val u = c.peekUndo() ?: run { Toast.makeText(this, R.string.nothing_to_undo, Toast.LENGTH_SHORT).show(); return }
        val draft = c.undoDraft(u, Ids.uuid(), System.currentTimeMillis(), SystemClock.elapsedRealtime())
        repo.run({ repo.persist(t.id, user, listOf(draft)) }) { r ->
            if (isDestroyed) return@run
            r.onFailure { e -> last.show(LastCard.Style.WARN, null, getString(R.string.persist_error_fmt, e.javaClass.simpleName), null) }
            r.onSuccess {
                val line = c.commitUndo(u)
                currentItem = u.itemId
                last.show(LastCard.Style.NEUTRAL, getString(R.string.last_undone), line?.name, line?.let { getString(R.string.last_undone_fmt, countedText(it), u.qty) })
                renderStats()
                renderList()
                feedback.warn()
                NetLoop.kick()
            }
        }
    }

    private fun showFind() {
        val c = counter ?: return
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val input = EditText(this).apply { setHint(R.string.find_hint); isSingleLine = true }
        val results = ListView(this)
        val empty = TextView(this).apply { setText(R.string.find_none); setPadding(0, pad, 0, pad); visibility = View.GONE }
        box.addView(input)
        box.addView(empty)
        box.addView(results, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (280 * resources.displayMetrics.density).toInt()))
        var found: List<InvLine> = emptyList()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.find_title).setView(box).setNegativeButton(R.string.close, null).create()
        fun update(q: String) {
            val s = q.trim().lowercase()
            found = if (s.isEmpty()) emptyList() else c.lines.filter { it.name.lowercase().contains(s) || it.article.lowercase().contains(s) || it.barcode.contains(s) }.sortedBy { it.lineNo }
            val shown = found
            results.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_2, android.R.id.text1, shown.map { it.name }) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent)
                    val l = shown[position]
                    v.findViewById<TextView>(android.R.id.text2).text = "${l.article} · ${l.barcode} · ${countedText(l)}"
                    return v
                }
            }
            empty.visibility = if (s.isNotEmpty() && found.isEmpty()) View.VISIBLE else View.GONE
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = update(s?.toString().orEmpty())
        })
        results.setOnItemClickListener { _, _, pos, _ ->
            currentItem = found[pos].itemId
            renderList()
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun confirmFinish() {
        val c = counter ?: return
        val t = task ?: return
        val user = session?.userUuid ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.finish_title)
            .setMessage(getString(R.string.finish_summary_fmt, c.positionsCounted, c.positionsTotal, c.pieces, c.discrepancies, c.unknownCount))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.btn_finish) { _, _ ->
                val withService = paired
                repo.run({ repo.finish(t.id, user, withService) }) { r ->
                    r.onSuccess {
                        if (withService) {
                            Toast.makeText(this, R.string.finish_queued, Toast.LENGTH_LONG).show()
                            NetLoop.kick(0)
                        }
                        finish()
                    }
                    r.onFailure { e -> Toast.makeText(this, getString(R.string.persist_error_fmt, e.javaClass.simpleName), Toast.LENGTH_LONG).show() }
                }
            }
            .show()
    }

    private fun showFinishedDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.task_finished_title)
            .setMessage(R.string.task_finished_msg)
            .setCancelable(false)
            .setNegativeButton(R.string.close) { _, _ -> finish() }
            .setPositiveButton(R.string.btn_restart_demo) { _, _ ->
                repo.run({ repo.resetDemo() }) { load() }
            }
            .show()
    }

    /** Выйти из задания, не завершая (release): служба освобождает задание. */
    private fun release() {
        val t = task ?: return
        NetLoop.kick(0)
        NetLoop.call({ api -> TaskService(api).release(t.uuid) }) { r ->
            r.onSuccess { finish() }
            r.onFailure { e -> Toast.makeText(this, if (e is uz.signa.tsd.net.OfflineException) getString(R.string.release_offline) else MessageText.of(this, e), Toast.LENGTH_LONG).show() }
        }
    }

    private fun openCamera() {
        val l = currentItem?.let { counter?.line(it) }
        val target = if (l != null && l.plan > l.fact) (l.plan - l.fact).toInt() else 0
        camera.launch(CameraActivity.intent(this, group = true, target = target))
    }

    // ---------------------------------------------------------------- тест-пачка (как в пробнике)

    private fun startBurst() {
        burstLeft = burstTotal
        burstRun = System.currentTimeMillis()
        main.post(burstStep)
    }

    private val burstStep = object : Runnable {
        override fun run() {
            val c = counter ?: return
            if (burstLeft <= 0 || isDestroyed) return
            val i = burstTotal - burstLeft
            val lines = c.lines.filter { !it.foreign }
            val l = lines[i % lines.size]
            val raw = when (i % 3) {
                0 -> l.barcode
                1 -> uz.signa.tsd.data.DemoSeed.code128(l.itemId.toInt())
                else -> burstMarking(l.barcode, i)
            }
            scanner.deliver(raw, SOURCE_BURST, SystemClock.elapsedRealtimeNanos())
            burstLeft--
            header.sub.text = getString(R.string.burst_running_fmt, i + 1, burstTotal)
            if (burstLeft > 0) main.postDelayed(this, BURST_STEP_MS)
            else Toast.makeText(this@InventoryActivity, R.string.burst_done, Toast.LENGTH_LONG).show()
        }
    }

    private fun burstMarking(ean: String, i: Int): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        var v = burstRun * 1_000_003L + i
        val serial = CharArray(13)
        for (k in 12 downTo 0) { serial[k] = alphabet[(v % alphabet.length).toInt()]; v /= alphabet.length }
        return "010" + ean + "21" + String(serial) + Gs.GS + "91EE07" + Gs.GS + "92" + "A".repeat(44)
    }

    private fun modeOf(source: String) = when (source) {
        SOURCE_BURST -> Metrics.MODE_BURST
        "routed" -> "routed"
        "camera" -> "camera"
        else -> Metrics.MODE_MANUAL
    }

    private fun typeOf(code: ScanCode, kind: CodeKind, ok: Boolean): String = when {
        !ok -> "REJECTED"
        kind == CodeKind.Marking -> "DATAMATRIX"
        kind == CodeKind.Internal -> "CODE128"
        else -> "EAN"
    }

    private enum class Sort { PLAN, NAME, TODO }

    companion object {
        const val EXTRA_BURST = "uz.signa.tsd.burst"
        const val EXTRA_TASK = "uz.signa.tsd.task"
        const val SCREEN = "inventory"
        private const val SOURCE_BURST = "burst"
        /** ~10 сканов в секунду, как тест-пачка пробника. */
        private const val BURST_STEP_MS = 100L
    }
}

/** Строки списка: имя + штрихкод, справа факт/план цветом (готово — зелёный, перебор — янтарный, ноль — серый). */
class LineAdapter : RecyclerView.Adapter<LineAdapter.Holder>() {
    private var items: List<InvLine> = emptyList()
    private val pos = HashMap<Long, Int>()
    var current: Long? = null
    var showPlan = true

    init {
        setHasStableIds(true)
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val code: TextView = v.findViewById(R.id.code)
        val qty: TextView = v.findViewById(R.id.qty)
    }

    fun submit(list: List<InvLine>) {
        replace(list)
        notifyDataSetChanged()
    }

    fun replace(list: List<InvLine>) {
        items = list
        pos.clear()
        list.forEachIndexed { i, l -> pos[l.itemId] = i }
    }

    fun sameOrder(list: List<InvLine>): Boolean = list.size == items.size && list.indices.all { list[it].itemId == items[it].itemId }

    fun indexOf(itemId: Long): Int = pos[itemId] ?: -1

    override fun getItemId(position: Int): Long = items[position].itemId
    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_inv_row, parent, false))

    override fun onBindViewHolder(h: Holder, position: Int) {
        val l = items[position]
        val ctx = h.itemView.context
        h.name.text = l.name
        h.code.text = l.barcode
        h.qty.text = if (showPlan) "${l.fact} / ${l.plan}" else l.fact.toString()
        h.qty.setTextColor(ctx.getColor(when {
            l.fact == 0L -> R.color.grey
            l.fact > l.plan -> R.color.amber
            l.fact == l.plan -> R.color.green
            else -> R.color.ink
        }))
        if (l.itemId == current) h.itemView.setBackgroundResource(R.drawable.row_current) else h.itemView.background = null
    }
}
