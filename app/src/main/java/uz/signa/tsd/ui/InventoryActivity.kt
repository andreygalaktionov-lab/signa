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
import uz.signa.tsd.domain.CatalogItem
import uz.signa.tsd.domain.CodeInput
import uz.signa.tsd.domain.DiscKind
import uz.signa.tsd.domain.DiscSummary
import uz.signa.tsd.domain.EventKind
import uz.signa.tsd.domain.FinishFlow
import uz.signa.tsd.domain.OpPolicy
import uz.signa.tsd.domain.Qty
import uz.signa.tsd.domain.QtyInput
import uz.signa.tsd.domain.SummarySource
import uz.signa.tsd.domain.Ids
import uz.signa.tsd.domain.InvDecision
import uz.signa.tsd.domain.InvLine
import uz.signa.tsd.domain.MeasureUnit
import uz.signa.tsd.domain.InventoryCounter
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.metrics.DrawProbe
import uz.signa.tsd.metrics.Metrics
import uz.signa.tsd.metrics.PendingFrame
import uz.signa.tsd.scan.Gs
import uz.signa.tsd.scan.ScanCode
import uz.signa.tsd.net.OfflineException
import uz.signa.tsd.sync.NetLoop
import uz.signa.tsd.sync.OutboxSender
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
    private val qtyPrompt by lazy { QtyPrompt(this) { scanner.dispatchKeyEvent(it) } }
    private val itemChoice by lazy { ItemChoice(this) { scanner.dispatchKeyEvent(it) } }
    private val probe = DrawProbe(SCREEN)
    private val main = Handler(Looper.getMainLooper())

    private var counter: InventoryCounter? = null
    private var task: TaskEntity? = null
    /** Настройки операции из панели (sync base): правка количества, недобор, товар не из задания. */
    private var policy = OpPolicy()
    private val early = ArrayList<ScanCode>()
    private var currentItem: Long? = null
    /** Инвентаризация или отгрузка: экран один, отличаются правила ([policy]) и слова. */
    private val kind by lazy { intent.getStringExtra(EXTRA_KIND) ?: Repository.KIND_INVENTORY }
    private val ship get() = kind == Repository.KIND_SHIPMENT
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
        if (codes.size == 1) handleScan(codes[0]) else if (codes.isNotEmpty()) handleBatch(codes)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_inventory)
        header = Header(this)
        applyInsets(findViewById(R.id.root), header.root, lightStatusBar = false)
        header.backTo(this)
        header.title.setText(if (ship) R.string.op_shipment else R.string.op_inventory)
        if (ship) sort = Sort.TODO // что ещё взять — сверху
        renderMenu()
        feedback = Feedback(this)
        last = LastCard(findViewById(R.id.root))
        last.show(LastCard.Style.NEUTRAL, null, getString(R.string.last_empty), getString(R.string.last_empty_hint))
        findViewById<TextView>(R.id.stat1_label).setText(R.string.stat_positions)
        findViewById<TextView>(R.id.stat2_label).setText(R.string.stat_pieces)
        findViewById<TextView>(R.id.stat3_label).setText(R.string.stat_no_item)
        list = findViewById(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        adapter.onClick = { showLineActions(it) }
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

    private val askQty: Boolean get() = Settings.askQty(this, kind)

    private fun renderMenu() {
        val menu = mutableListOf<Pair<Int, () -> Unit>>(
            (if (askQty) R.string.menu_qty_one else R.string.menu_qty_ask) to { toggleAskQty() },
            R.string.cam_title to { openCamera() },
            R.string.menu_undo to { undo() },
        )
        if (paired) menu += R.string.menu_release to { release() }
        menu += R.string.menu_text_size to { showTextSizeDialog() }
        menu += R.string.menu_debug to { startActivity(Intent(this, DebugActivity::class.java)) }
        header.menu(*menu.toTypedArray())
    }

    private fun renderSub() {
        val t = task ?: return
        header.sub.text = "${t.number} · ${if (ship) t.counterparty.orEmpty() else t.warehouse}".removeSuffix(" · ") + if (askQty) " · " + getString(R.string.qty_mode_on) else ""
    }

    /** Режим количества — выбор кладовщика; «Ручная правка количества: запрещена» в панели его не даёт включить. */
    private fun toggleAskQty() = refreshPolicy { p ->
        if (!askQty && !p.canSetQty) { Toast.makeText(this, R.string.edit_qty_forbidden, Toast.LENGTH_LONG).show(); return@refreshPolicy }
        Settings.setAskQty(this, kind, !askQty)
        renderMenu()
        renderSub()
    }

    override fun onKeys(text: String) = qtyPrompt.type(text)

    override fun onDestroy() {
        window.decorView.viewTreeObserver.let { if (it.isAlive) it.removeOnDrawListener(drawListener) }
        main.removeCallbacksAndMessages(null)
        if (::feedback.isInitialized) feedback.release()
        qtyPrompt.close()
        itemChoice.close()
        super.onDestroy()
    }

    private fun load() {
        val taskId = intent.getLongExtra(EXTRA_TASK, 0L)
        val demo = !paired
        repo.run({
            if (demo) repo.ensureSeeded()
            if (Metrics.dbInfo == null) Metrics.dbInfo = repo.pragmas()
            val t = (if (taskId != 0L) repo.task(taskId) else if (demo) repo.inventoryTask() else null) ?: error("no inventory task")
            if (!Repository.isOpen(t)) Pair(t, null) else Pair(t, repo.loadInventory(t.id))
        }) { r ->
            val (t, data) = r.getOrElse { e -> Toast.makeText(this, e.toString(), Toast.LENGTH_LONG).show(); finish(); return@run }
            task = t
            renderSub()
            if (data == null) {
                if (paired) { Toast.makeText(this, goneText(t), Toast.LENGTH_LONG).show(); finish() } else showFinishedDialog()
                return@run
            }
            applyLoaded(data)
        }
    }

    private fun goneText(t: TaskEntity) = when {
        t.status == "cancelled" -> R.string.err_task_cancelled
        !t.taken -> R.string.task_gone
        ship -> R.string.ship_finished_title
        else -> R.string.task_finished_title
    }

    /** Задание изменили в 1С или отменили, пока экран открыт или был закрыт. */
    private val taskListener: () -> Unit = { checkChanged() }

    private fun checkChanged() {
        val shown = task ?: return
        if (counter == null || !paired) return
        repo.run({ repo.task(shown.id) }) { r ->
            val now = r.getOrNull() ?: return@run
            if (isFinishing || now.version == shown.version && Repository.isOpen(now)) return@run
            load()
            if (Repository.isOpen(now)) {
                last.show(LastCard.Style.WARN, null, getString(R.string.task_changed), getString(R.string.task_changed_hint))
                feedback.warn()
            }
        }
    }

    /** Служба отклонила сканы: факт на ТСД уже откатан — перечитать строки. */
    override fun onRejected() {
        if (counter != null) load()
    }

    override fun onResume() {
        super.onResume()
        refreshPolicy()
        NetLoop.addTaskListener(taskListener)
        checkChanged()
    }

    override fun onPause() {
        NetLoop.removeTaskListener(taskListener)
        super.onPause()
    }

    /** Настройки могли смениться в панели (sync раз в 30 с): перечитать при возврате на экран и перед действиями. */
    private fun refreshPolicy(then: (OpPolicy) -> Unit = {}) {
        repo.run({ repo.opPolicy(kind) }) { r ->
            r.getOrNull()?.let { p ->
                policy = p
                counter?.let { it.foreignAllowed = p.foreignAllowed; it.overAllowed = p.overAllowed }
                then(p)
            }
        }
    }

    private fun applyLoaded(data: InventoryData) {
        policy = data.policy
        counter = InventoryCounter(data.lines, data.catalog, data.marks, data.undo, data.unknown, data.policy.foreignAllowed, data.policy.overAllowed)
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

    /** [chosen] — товар, выбранный кладовщиком, если код подходит нескольким. */
    private fun handleScan(code: ScanCode, chosen: CatalogItem? = null) {
        // Сначала ответ по прошлому скану: какой это товар.
        if (itemChoice.isOpen) { feedback.error(); return }
        // Окно количества открыто: следующий скан подтверждает введённое число. Неверное число — новый скан не берём.
        if (qtyPrompt.isOpen && !qtyPrompt.confirm()) { feedback.error(); return }
        val c = counter ?: run { early += code; return }
        val check = CodeInput.check(code)
        if (chosen == null && code.source != SOURCE_BURST) {
            val choices = c.choices(check)
            if (choices.isNotEmpty()) {
                feedback.warn()
                itemChoice.show(choices, { c.line(it.id) != null },
                    onCancel = { last.show(LastCard.Style.NEUTRAL, getString(R.string.qty_cancelled), shortCode(check.value!!), null); askNext() },
                ) { handleScan(code, it); askNext() }
                return
            }
        }
        val item = chosen ?: check.value?.takeIf { check.ok }?.let { c.catalog.find(it) }
        // Мерный товар: «скан = +1 кг» неверен, поэтому вес или длину спрашиваем всегда, и это не «ручная правка».
        val measured = item != null && check.kind != CodeKind.Marking && c.catalog.needsQty(check.value!!, item)
        if ((measured || askQty && policy.canSetQty) && code.source != SOURCE_BURST) {
            if (item != null && check.kind != CodeKind.Marking && (c.foreignAllowed || c.line(item.id) != null)) {
                feedback.ok()
                val factor = c.catalog.factor(check.value!!, item.id)
                val hint = when {
                    measured -> getString(R.string.qty_unit_fmt, item.unit.name)
                    factor != Qty.ONE -> getString(R.string.qty_pack_fmt, Qty.text(factor) + " " + item.unit.name.ifEmpty { getString(R.string.unit_pcs) })
                    else -> null
                }
                qtyPrompt.show(item.name, hint, measured,
                    onCancel = { last.show(LastCard.Style.NEUTRAL, getString(R.string.qty_cancelled), item.name, null); askNext() }) { n -> record(code, n, chosen); askNext() }
                return
            }
        }
        record(code, Qty.ONE, chosen)
    }

    /** Из пачки камеры — по одному: мерные товары и коды, которые подходят нескольким товарам. */
    private val toAsk = ArrayDeque<ScanCode>()

    private fun askNext() {
        if (!qtyPrompt.isOpen && !itemChoice.isOpen) toAsk.removeFirstOrNull()?.let { handleScan(it) }
    }

    /** Решение → запись → экран. [units] — сколько единиц этого штрихкода. */
    private fun record(code: ScanCode, units: Long, chosen: CatalogItem? = null) {
        val c = counter ?: run { early += code; return }
        val t = task ?: return
        val user = session?.userUuid ?: return
        val check = CodeInput.check(code)
        val d = c.decide(check, Ids.uuid(), units, chosen)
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
                if (c !== counter) load() // строки перечитали, пока скан записывался
                showDecision(d, line)
                renderStats()
                updateRow(line)
                renderedSeq = p.seqs.last()
                probe.add(PendingFrame(renderedSeq, code.t0Nanos, mode, type))
                beep(d, line)
                if (draft.syncable) NetLoop.kick() // сеть — потом и на своём потоке, не на пути скана
            }
        }
    }

    /** Пачка с камеры: решения по порядку, запись — одной транзакцией. */
    private fun handleBatch(all: List<ScanCode>) {
        val c = counter ?: run { early += all; return }
        val (ask, codes) = all.partition { s -> CodeInput.check(s).let { it.ok && (c.choices(it).isNotEmpty() || it.kind != CodeKind.Marking && c.catalog.needsQty(it.value!!)) } }
        toAsk += ask
        askNext()
        if (codes.isEmpty()) return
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
                if (c !== counter) load()
                val counted = decisions.count { it.first is InvDecision.Count }
                val over = decisions.count { it.first is InvDecision.Over }
                if (lastLine != null && counted > 0) {
                    currentItem = lastLine.itemId
                    last.show(LastCard.Style.OK, getString(R.string.last_accepted_fmt, counted.toString()), lastLine.name, countedText(lastLine) + if (over > 0) " · " + getString(R.string.last_over_batch_fmt, over) else "")
                } else lastDecision?.let { showDecision(it, null) }
                renderStats()
                renderList()
                renderedSeq = p.seqs.last()
                if (over > 0) feedback.error() else feedback.ok()
                NetLoop.kick()
            }
        }
    }

    private fun showDecision(d: InvDecision, line: InvLine?) {
        when (d) {
            is InvDecision.Count -> {
                currentItem = d.item.id
                val l = line ?: return
                if (ship && l.over) last.show(LastCard.Style.WARN, getString(R.string.last_over_allowed), l.name, countedText(l))
                else if (ship && counter?.lines?.all { it.fact >= it.plan } == true) last.show(LastCard.Style.OK, getString(R.string.ship_all_done), l.name, countedText(l))
                else if (d.inTask) last.show(LastCard.Style.OK, getString(R.string.last_accepted_fmt, Qty.show(d.qty, l.unit)), l.name, countedText(l))
                // «Товар не из задания: с предупреждением» — засчитан, но карточка жёлтая и звук предупреждения.
                else last.show(LastCard.Style.WARN, getString(R.string.last_accepted_fmt, Qty.show(d.qty, l.unit)) + " · " + getString(R.string.last_foreign),
                    l.name, countedText(l) + " · " + getString(R.string.last_foreign_hint))
            }
            is InvDecision.Foreign -> {
                last.show(LastCard.Style.WARN, getString(R.string.last_foreign_forbidden), d.item.name, getString(if (ship) R.string.ship_put_back else R.string.last_foreign_forbidden_hint))
            }
            is InvDecision.Over -> {
                currentItem = d.item.id
                last.show(LastCard.Style.WARN, getString(R.string.last_over), d.item.name,
                    if (d.left > 0) getString(R.string.last_over_left_fmt, Qty.show(d.left, d.item.unit), Qty.show(d.qty, d.item.unit)) else getString(R.string.ship_put_back))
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
        if (adapter.showPlan) getString(if (ship) R.string.ship_picked_fmt else R.string.last_counted_fmt, Qty.text(l.fact), Qty.show(l.plan, l.unit))
        else getString(R.string.last_counted_noplan_fmt, Qty.show(l.fact, l.unit))

    private fun beep(d: InvDecision, line: InvLine?) = when (d) {
        is InvDecision.Count -> if (d.inTask && !(ship && line?.over == true)) feedback.ok() else feedback.warn()
        is InvDecision.DuplicateMark -> feedback.warn()
        else -> feedback.error()
    }

    private fun renderStats() {
        val c = counter ?: return
        val root = findViewById<View>(R.id.root)
        root.findViewById<TextView>(R.id.stat1_value).text = "${c.positionsCounted}/${c.positionsTotal}"
        root.findViewById<ProgressBar>(R.id.stat1_progress).progress =
            if (c.positionsTotal == 0) 0 else c.positionsCounted * 1000 / c.positionsTotal
        root.findViewById<TextView>(R.id.stat2_value).text = Qty.text(c.pieces)
        root.findViewById<TextView>(R.id.stat3_value).text = c.unknownCount.toString()
    }

    private fun renderSort() {
        sortView.text = getString(R.string.list_item_fmt, getString(when (sort) { Sort.PLAN -> R.string.sort_plan; Sort.NAME -> R.string.sort_name; Sort.TODO -> if (ship) R.string.ship_sort_todo else R.string.sort_todo }))
    }

    private fun sorted(lines: Collection<InvLine>): List<InvLine> = when (sort) {
        Sort.PLAN -> lines.sortedBy { it.lineNo }
        Sort.NAME -> lines.sortedBy { it.name }
        Sort.TODO -> lines.sortedWith(compareBy<InvLine> {
            when {
                ship && it.over -> 0 // лишнее: убрать
                it.fact >= it.plan && it.plan > 0 || it.foreign -> 2
                else -> 1
            }
        }.thenBy { it.lineNo })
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
                if (u.kind == EventKind.SCAN) last.show(LastCard.Style.NEUTRAL, getString(R.string.last_undone), line?.name, line?.let { getString(R.string.last_undone_fmt, countedText(it), Qty.show(u.qty, it.unit)) })
                else last.show(LastCard.Style.NEUTRAL, getString(R.string.last_edit_undone), line?.name, line?.let { countedText(it) })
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

    // ---------------------------------------------------------------- правка строки

    /**
     * Действия со строкой (нажатие на строку): «Задать количество» — по настройке «Ручная правка количества»
     * (запрещена — действия нет, вместо него подсказка); «Обнулить строку» — любому. Товар со строками в
     * упаковках не правится (правка службы относится к одной строке).
     */
    private fun showLineActions(l: InvLine) {
        if (session == null) return
        repo.run({ repo.opPolicy(kind) }) { r ->
            if (isFinishing) return@run
            val p = r.getOrNull() ?: return@run
            policy = p
            counter?.let { it.foreignAllowed = p.foreignAllowed; it.overAllowed = p.overAllowed }
            val line = counter?.line(l.itemId) ?: return@run
            val canSet = line.editable && p.canSetQty
            val canReset = line.editable
            val pad = (16 * resources.displayMetrics.density).toInt()
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad + pad / 2, pad / 2, pad, 0) }
            box.addView(TextView(this).apply { text = countedText(line); setTextColor(getColor(R.color.ink)); textSize = 16f })
            val hint = when {
                !line.editable -> R.string.edit_not_editable
                !canSet -> R.string.edit_qty_forbidden
                else -> 0
            }
            if (hint != 0) box.addView(TextView(this).apply { setText(hint); setTextColor(getColor(R.color.ink_2)); setPadding(0, pad / 2, 0, 0) })
            var dialog: AlertDialog? = null
            fun action(text: Int, run: () -> Unit) {
                box.addView(TextView(this).apply {
                    setText(text)
                    setTextColor(getColor(R.color.blue))
                    textSize = 17f
                    setPadding(0, pad, 0, pad)
                    val tv = android.util.TypedValue()
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    setBackgroundResource(tv.resourceId)
                    setOnClickListener { dialog?.dismiss(); run() }
                })
            }
            if (canSet) action(R.string.edit_set_qty) { askQty(line) }
            if (canReset) action(R.string.edit_reset) { askReset(line) }
            dialog = AlertDialog.Builder(this).setTitle(line.name).setView(box).setNegativeButton(R.string.close, null).show()
        }
    }

    /** Количество — только цифры (не свободный текст). Больше 7 знаков — отказ: так ловится штрихкод, введённый сканером-клавиатурой. */
    private fun askQty(l: InvLine) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val fraction = l.unit.measured || l.fact % Qty.ONE != 0L
        val input = EditText(this).apply {
            inputType = QtyPrompt.numberType(fraction)
            keyListener = android.text.method.DigitsKeyListener.getInstance(if (fraction) "0123456789.," else "0123456789")
            if (fraction) setHint(R.string.edit_qty_hint)
            isSingleLine = true
            setText(Qty.text(l.fact))
            selectAll()
        }
        val box = LinearLayout(this).apply { setPadding(pad + pad / 2, pad / 2, pad + pad / 2, 0); addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        val d = AlertDialog.Builder(this).setTitle(getString(R.string.edit_qty_title) + " · " + l.name).setView(box)
            .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.edit_set_qty, null).create()
        d.setOnShowListener {
            input.requestFocus()
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val qty = QtyInput.parse(input.text.toString(), fraction)
                if (qty == null) { input.error = getString(if (fraction) R.string.edit_qty_bad else R.string.qty_bad_whole); return@setOnClickListener }
                if (counter?.overLimit(l.itemId, qty) == true) { input.error = getString(R.string.edit_over_fmt, Qty.show(l.plan, l.unit)); return@setOnClickListener }
                d.dismiss()
                applyEdit(l, qty)
            }
        }
        d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        d.show()
    }

    private fun askReset(l: InvLine) {
        AlertDialog.Builder(this).setTitle(R.string.edit_reset_title).setMessage(getString(R.string.edit_reset_msg_fmt, l.name, Qty.show(l.fact, l.unit)))
            .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.edit_reset) { _, _ -> applyEdit(l, null) }.show()
    }

    /** Правка — событие в журнал (outbox) и факт одной транзакцией, как скан; на службу — в фоне. qty = null — обнулить. */
    private fun applyEdit(l: InvLine, qty: Long?) {
        val c = counter ?: return
        val t = task ?: return
        val user = session?.userUuid ?: return
        val draft = c.editDraft(l.itemId, qty, Ids.uuid(), System.currentTimeMillis(), SystemClock.elapsedRealtime())
            ?: run { Toast.makeText(this, R.string.edit_same, Toast.LENGTH_SHORT).show(); return }
        repo.run({ repo.persist(t.id, user, listOf(draft)) }) { r ->
            if (isDestroyed) return@run
            r.onFailure { e -> last.show(LastCard.Style.WARN, null, getString(R.string.persist_error_fmt, e.javaClass.simpleName), null) }
            r.onSuccess {
                val line = c.commitEdit(draft)
                currentItem = l.itemId
                last.show(LastCard.Style.NEUTRAL, getString(if (qty == null) R.string.last_reset else R.string.last_set_qty), line?.name, line?.let { countedText(it) })
                renderStats()
                renderList()
                feedback.ok()
                NetLoop.kick()
            }
        }
    }

    // ---------------------------------------------------------------- завершение: сводка расхождений

    /**
     * «Завершить» → вопрос (при слепом пересчёте — предупреждение, что сейчас будет показан план) → сводка расхождений
     * одним экраном → явное подтверждение → завершение в очередь с подтверждёнными строками. «Недобор: запретить» при
     * недостаче — завершить нельзя, объяснение на сводке. Сводку считает служба, если есть связь (FinishFlow).
     */
    private fun confirmFinish() {
        val c = counter ?: return
        if (task == null) return
        if (ship) { refreshPolicy { obtainSummary() }; return } // сводка и есть вопрос
        val blind = paired && !adapter.showPlan
        AlertDialog.Builder(this)
            .setTitle(R.string.finish_title)
            .setMessage(getString(R.string.finish_summary_fmt, c.positionsCounted, c.positionsTotal, Qty.text(c.pieces), if (adapter.showPlan) c.discrepancies else 0, c.unknownCount)
                .let { if (!adapter.showPlan) it.lines().filterIndexed { i, _ -> i != 2 }.joinToString("\n") else it } +
                "\n\n" + getString(if (blind) R.string.finish_ask_blind else R.string.finish_ask))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.btn_continue) { _, _ -> refreshPolicy { obtainSummary() } }
            .show()
    }

    private fun obtainSummary() {
        val c = counter ?: return
        val t = task ?: return
        if (!paired) { showSummary(DiscSummary.local(c.lines, policy)); return }
        val p = policy
        val wait = AlertDialog.Builder(this).setMessage(R.string.sum_loading).setCancelable(false).show()
        val user = session?.userUuid
        NetLoop.call({ api ->
            OutboxSender(api, repo).flush() // сначала свои сканы и правки — сводка по актуальному факту
            TaskService(api).discrepancies(t.uuid, p, user)
        }) { r ->
            wait.dismiss()
            if (isFinishing) return@call
            r.onSuccess { showSummary(it) }
            r.onFailure { e ->
                if (e !is OfflineException) { Toast.makeText(this, MessageText.of(this, e), Toast.LENGTH_LONG).show(); return@onFailure }
                when (FinishFlow.source(paired = true, online = false, showPlan = adapter.showPlan)) {
                    SummarySource.NEED_CONNECTION -> AlertDialog.Builder(this).setTitle(R.string.sum_title).setMessage(R.string.sum_need_connection)
                        .setNegativeButton(R.string.btn_back_to_count, null).setPositiveButton(R.string.btn_retry) { _, _ -> obtainSummary() }.show()
                    else -> showSummary(DiscSummary.local(c.lines, p))
                }
            }
        }
    }

    private fun showSummary(s: DiscSummary) {
        val c = counter ?: return
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad + pad / 2, pad / 2, pad + pad / 2, pad / 2) }
        fun text(t: String, color: Int = R.color.ink, size: Float = 15f, top: Int = pad / 2) =
            box.addView(TextView(this).apply { text = t; setTextColor(getColor(color)); textSize = size; setPadding(0, top, 0, 0) })
        text(getString(R.string.sum_counts_fmt, s.matched, s.total, s.shortage, s.surplus, s.foreign), size = 16f, top = 0)
        if (!s.fromService) text(getString(R.string.sum_local), R.color.amber)
        if (s.blocked) text(getString(if (s.overBlocked) R.string.err_over_finish else if (ship) R.string.ship_sum_blocked else R.string.sum_blocked), R.color.amber, 16f)
        if (s.lines.isEmpty()) text(getString(R.string.sum_none), R.color.green)
        val order = s.lines.sortedBy { it.kind.ordinal }
        for (l in order.take(SUMMARY_SHOWN)) {
            val name = c.line(l.itemId)?.name ?: c.catalog.item(l.itemId)?.name ?: "#${l.itemId}"
            val plan = l.plan ?: 0
            val unit = c.catalog.item(l.itemId)?.unit ?: MeasureUnit.NONE
            val detail = when (l.kind) {
                DiscKind.SHORTAGE -> getString(R.string.sum_shortage_fmt, Qty.text(l.fact), Qty.show(plan, unit), Qty.show(plan - l.fact, unit))
                DiscKind.SURPLUS -> getString(R.string.sum_surplus_fmt, Qty.text(l.fact), Qty.show(plan, unit), Qty.show(l.fact - plan, unit))
                DiscKind.FOREIGN -> getString(R.string.sum_foreign_fmt, Qty.show(l.fact, unit))
            }
            text(name, size = 15f, top = pad / 2)
            text(detail, if (l.kind == DiscKind.FOREIGN) R.color.ink_2 else R.color.amber, 14f, 0)
        }
        if (order.size > SUMMARY_SHOWN) text(getString(R.string.sum_more_fmt, order.size - SUMMARY_SHOWN), R.color.ink_2)
        val comment = if (policy.askComment && !s.blocked && s.lines.isNotEmpty()) EditText(this).apply {
            setHint(R.string.finish_comment_hint)
            filters = arrayOf(android.text.InputFilter.LengthFilter(500))
            box.addView(this)
        } else null
        val scroll = android.widget.ScrollView(this).apply { addView(box) }
        val b = AlertDialog.Builder(this).setTitle(R.string.sum_title).setView(scroll).setCancelable(false)
            .setNegativeButton(if (ship) R.string.ship_back else R.string.btn_back_to_count, null)
        if (!s.blocked) b.setPositiveButton(R.string.btn_confirm_finish) { _, _ -> doFinish(s.confirmedLineIds, comment?.text?.toString()?.trim()?.ifEmpty { null }) }
        b.show()
    }

    private fun doFinish(confirmed: List<Long>, comment: String?) {
        val t = task ?: return
        val user = session?.userUuid ?: return
        val withService = paired
        repo.run({ repo.finish(t.id, user, withService, confirmed, comment) }) { r ->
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
        NetLoop.call({ api ->
            OutboxSender(api, repo).flush() // сначала свои сканы: потом задание может взять другой ТСД
            TaskService(api).release(t.uuid)
            repo.onDb { repo.untake(t.id) }
        }) { r ->
            r.onSuccess { finish() }
            r.onFailure { e -> Toast.makeText(this, if (e is uz.signa.tsd.net.OfflineException) getString(R.string.release_offline) else MessageText.of(this, e), Toast.LENGTH_LONG).show() }
        }
    }

    private fun openCamera() {
        val l = currentItem?.let { counter?.line(it) }
        val target = if (l != null && l.plan > l.fact) ((l.plan - l.fact + Qty.ONE - 1) / Qty.ONE).toInt() else 0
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
        const val EXTRA_KIND = "uz.signa.tsd.kind"
        const val SCREEN = "inventory"
        private const val SOURCE_BURST = "burst"
        /** ~10 сканов в секунду, как тест-пачка пробника. */
        private const val BURST_STEP_MS = 100L
        /** Строк в сводке расхождений на экране (остальные — «…и ещё N»). */
        private const val SUMMARY_SHOWN = 200

    }
}

/** Строки списка: имя + штрихкод, справа факт/план цветом (готово — зелёный, перебор — янтарный, ноль — серый). */
class LineAdapter : RecyclerView.Adapter<LineAdapter.Holder>() {
    private var items: List<InvLine> = emptyList()
    private val pos = HashMap<Long, Int>()
    var current: Long? = null
    var showPlan = true
    /** Нажатие на строку — действия со строкой (задать количество, обнулить). */
    var onClick: ((InvLine) -> Unit)? = null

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
        h.qty.text = if (showPlan) Qty.text(l.fact) + " / " + Qty.show(l.plan, l.unit) else Qty.show(l.fact, l.unit)
        h.qty.setTextColor(ctx.getColor(when {
            l.fact == 0L -> R.color.grey
            l.fact > l.plan -> R.color.amber
            l.fact == l.plan -> R.color.green
            else -> R.color.ink
        }))
        if (l.itemId == current) h.itemView.setBackgroundResource(R.drawable.row_current) else h.itemView.background = null
        h.itemView.setOnClickListener { onClick?.invoke(l) }
    }
}
