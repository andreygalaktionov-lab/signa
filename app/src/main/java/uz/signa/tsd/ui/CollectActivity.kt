package uz.signa.tsd.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import uz.signa.tsd.R
import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.codes.CodeKind
import uz.signa.tsd.data.Repository
import uz.signa.tsd.data.TaskEntity
import uz.signa.tsd.domain.CodeInput
import uz.signa.tsd.domain.CollectDecision
import uz.signa.tsd.domain.CollectEntry
import uz.signa.tsd.domain.CollectSession
import uz.signa.tsd.domain.Ids
import uz.signa.tsd.domain.Qty
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.metrics.DrawProbe
import uz.signa.tsd.metrics.Metrics
import uz.signa.tsd.metrics.PendingFrame
import uz.signa.tsd.scan.ScanCode
import uz.signa.tsd.sync.NetLoop

/**
 * Макет 4: сбор штрихкодов. Код проходит фильтр (отказ — янтарная карточка с объяснением), известный — к товару,
 * неизвестный — в «Без товара» (уйдёт в файл как есть). Свободного ввода товара нет (решение владельца).
 */
class CollectActivity : BaseActivity() {
    private lateinit var header: Header
    private val qtyPrompt by lazy { QtyPrompt(this) { scanner.dispatchKeyEvent(it) } }
    private lateinit var last: LastCard
    private lateinit var feedback: Feedback
    private val adapter = CollectAdapter()
    private val probe = DrawProbe(SCREEN)
    private var renderedSeq = 0L
    private var collect: CollectSession? = null
    private var task: TaskEntity? = null
    private val early = ArrayList<ScanCode>()
    private val drawListener = ViewTreeObserver.OnDrawListener { probe.onDrawn(renderedSeq) }

    private val camera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data ?: return@registerForActivityResult
        if (r.resultCode == RESULT_OK) CameraActivity.codes(data).let { if (it.size == 1) onScan(it[0]) else handleBatch(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_collect)
        header = Header(this)
        applyInsets(findViewById(R.id.root), header.root, lightStatusBar = false)
        header.backTo(this)
        header.title.setText(R.string.op_collect)
        renderMode()
        header.camera.visibility = View.VISIBLE
        header.camera.setOnClickListener { camera.launch(CameraActivity.intent(this, group = false, target = 0)) }
        feedback = Feedback(this)
        last = LastCard(findViewById(R.id.root))
        last.show(LastCard.Style.NEUTRAL, null, getString(R.string.collect_empty), getString(R.string.last_empty_hint))
        findViewById<TextView>(R.id.stat1_label).setText(R.string.stat_codes)
        findViewById<TextView>(R.id.stat2_label).setText(R.string.stat_with_item)
        findViewById<TextView>(R.id.stat3_label).setText(R.string.stat_no_item)
        findViewById<View>(R.id.stat1_progress).visibility = View.GONE
        val list = findViewById<RecyclerView>(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.itemAnimator = null
        adapter.itemsTitle = getString(R.string.collect_section_items)
        adapter.unboundTitle = getString(R.string.collect_section_unbound)
        findViewById<View>(R.id.finish).setOnClickListener { confirmFinish() }
        ScanExtrasIntent.take(intent)?.let { early += it }
        window.decorView.viewTreeObserver.addOnDrawListener(drawListener)
        val withService = paired
        val owner = session?.userUuid
        repo.run({
            if (!withService) repo.ensureSeeded()
            if (Metrics.dbInfo == null) Metrics.dbInfo = repo.pragmas()
            repo.openCollect(owner, withService)
        }) { r ->
            val data = r.getOrElse { e -> Toast.makeText(this, e.toString(), Toast.LENGTH_LONG).show(); finish(); return@run }
            task = data.task
            collect = CollectSession(data.catalog, data.entries)
            render()
            val pending = ArrayList(early)
            early.clear()
            handleBatch(pending)
        }
    }

    private val askQty: Boolean get() = Settings.askQty(this, Repository.KIND_COLLECT)

    /** Меню и подпись шапки: режим количества виден всегда. */
    private fun renderMode() {
        header.sub.text = session?.name.orEmpty() + if (askQty) " · " + getString(R.string.qty_mode_on) else ""
        header.menu(
            (if (askQty) R.string.menu_qty_one else R.string.menu_qty_ask) to {
                Settings.setAskQty(this, Repository.KIND_COLLECT, !askQty)
                renderMode()
            },
            R.string.cam_title to { camera.launch(CameraActivity.intent(this, group = true, target = 0)) },
            R.string.menu_undo to { undo() },
            R.string.menu_text_size to { showTextSizeDialog() },
            R.string.menu_debug to { startActivity(Intent(this, DebugActivity::class.java)) },
        )
    }

    override fun onKeys(text: String) = qtyPrompt.type(text)

    private fun undo() {
        val s = collect ?: return
        val t = task ?: return
        val user = session?.userUuid ?: return
        val d = s.peekUndo() ?: run { Toast.makeText(this, R.string.nothing_to_undo, Toast.LENGTH_SHORT).show(); return }
        val draft = s.undoDraft(d, Ids.uuid(), System.currentTimeMillis(), SystemClock.elapsedRealtime())
        repo.run({ repo.persist(t.id, user, listOf(draft)) }) { r ->
            if (isDestroyed) return@run
            r.onFailure { e -> last.show(LastCard.Style.WARN, null, getString(R.string.persist_error_fmt, e.javaClass.simpleName), null) }
            r.onSuccess {
                s.commitUndo(d)
                last.show(LastCard.Style.NEUTRAL, getString(R.string.last_undone), (d as? CollectDecision.Known)?.item?.name ?: shortCode(d.check.value ?: ""), null)
                render()
                feedback.warn()
                NetLoop.kick()
            }
        }
    }

    override fun onDestroy() {
        window.decorView.viewTreeObserver.let { if (it.isAlive) it.removeOnDrawListener(drawListener) }
        if (::feedback.isInitialized) feedback.release()
        qtyPrompt.close()
        super.onDestroy()
    }

    override fun onScan(code: ScanCode) {
        // Окно количества открыто: следующий скан подтверждает введённое число. Неверное число — новый скан не берём.
        if (qtyPrompt.isOpen && !qtyPrompt.confirm()) { feedback.error(); return }
        val s = collect
        if (s != null) {
            val check = CodeInput.check(code)
            val value = check.value
            if ((askQty || value != null && s.catalog.needsQty(value)) && check.ok && value != null && check.kind != CodeKind.Marking) {
                feedback.ok()
                val item = s.catalog.find(value)
                val name = item?.name ?: shortCode(value)
                val measured = s.catalog.needsQty(value)
                qtyPrompt.show(name, if (measured) getString(R.string.qty_unit_fmt, item?.unit?.name) else null, measured,
                    onCancel = { last.show(LastCard.Style.NEUTRAL, getString(R.string.qty_cancelled), name, null); askNext() }) { n ->
                    handle(listOf(code), n)
                    askNext()
                }
                return
            }
        }
        handle(listOf(code))
    }

    /** Пачка с камеры: мерные товары — по одному с вопросом о количестве, остальные — сразу. */
    private fun handleBatch(codes: List<ScanCode>) {
        val s = collect ?: run { early += codes; return }
        val (ask, plain) = codes.partition { c -> CodeInput.check(c).let { it.ok && it.kind != CodeKind.Marking && s.catalog.needsQty(it.value!!) } }
        if (plain.isNotEmpty()) handle(plain)
        toAsk += ask
        askNext()
    }

    private val toAsk = ArrayDeque<ScanCode>()

    private fun askNext() {
        if (!qtyPrompt.isOpen) toAsk.removeFirstOrNull()?.let { onScan(it) }
    }

    /** Один скан или пачка с камеры — одной транзакцией. */
    private fun handle(codes: List<ScanCode>, units: Long = Qty.ONE) {
        val s = collect ?: run { early += codes; return }
        val t = task ?: return
        val user = session?.userUuid ?: return
        val now = System.currentTimeMillis()
        val el = SystemClock.elapsedRealtime()
        val decisions = codes.map { s.decide(CodeInput.check(it), Ids.uuid(), units) }
        val drafts = decisions.mapIndexed { i, d -> s.draft(d, codes[i].text, codes[i].source, now, el, CodeInput.wireType(codes[i])) }
        val first = codes.first()
        val mode = if (first.source == "camera") "camera" else if (first.source == "routed") "routed" else Metrics.MODE_MANUAL
        repo.run({ repo.persist(t.id, user, drafts) }) { r ->
            if (isDestroyed) return@run
            r.onFailure { e ->
                Metrics.persistErrors++
                last.show(LastCard.Style.WARN, null, getString(R.string.persist_error_fmt, e.javaClass.simpleName), null)
                feedback.error()
            }
            r.onSuccess { p ->
                Metrics.persist(SCREEN, mode, Metrics.TYPE_ALL).add(p.nanos)
                decisions.forEach { s.commit(it) }
                val d = decisions.last()
                showDecision(d, decisions.filter { it !is CollectDecision.Rejected }.sumOf { it.units })
                adapter.current = d.check.value
                render()
                renderedSeq = p.seqs.last()
                if (codes.size == 1) probe.add(PendingFrame(renderedSeq, first.t0Nanos, mode, Metrics.TYPE_ALL))
                if (d is CollectDecision.Rejected) feedback.error() else feedback.ok()
                if (drafts.any { it.syncable }) NetLoop.kick()
            }
        }
    }

    private fun showDecision(d: CollectDecision, accepted: Long) {
        val c = d.check
        when (d) {
            is CollectDecision.Known -> last.show(LastCard.Style.OK, getString(R.string.last_accepted_fmt, Qty.show(accepted, d.item.unit)), d.item.name,
                getString(R.string.collect_known_fmt, CodeInput.typeLabel(c.type) + " " + shortCode(c.value ?: "")))
            is CollectDecision.Unbound -> last.show(
                if (c.warning != null) LastCard.Style.WARN else LastCard.Style.OK,
                getString(R.string.collect_unbound_added), shortCode(c.value ?: ""),
                CodeInput.typeLabel(c.type) + if (c.warning == BarcodeValidator.Reasons.INTERNAL_STORE) " · " + getString(R.string.warn_internal_store) else "",
            )
            is CollectDecision.Rejected -> {
                Metrics.rejected++
                last.show(LastCard.Style.WARN, null, getString(R.string.last_rejected_fmt, ReasonText.title(this, c.reason)), ReasonText.hint(this, c.reason))
            }
        }
    }

    private fun render() {
        val s = collect ?: return
        findViewById<TextView>(R.id.stat1_value).text = s.codes.toString()
        findViewById<TextView>(R.id.stat2_value).text = s.withItemCount.toString()
        findViewById<TextView>(R.id.stat3_value).text = s.unboundCount.toString()
        adapter.submit(s.withItem, s.unbound)
    }

    private fun confirmFinish() {
        val s = collect ?: return
        val t = task ?: return
        val user = session?.userUuid ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.collect_finish_title)
            .setMessage(getString(R.string.collect_finish_msg_fmt, s.codes, s.unboundCount))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.btn_finish_send) { _, _ ->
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

    companion object {
        const val SCREEN = "collect"
    }
}

/** Список сбора: раздел «Товары», затем «Без товара — уйдут в файл как есть»; у кода — чип вида и количество. */
class CollectAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private sealed interface Row
    private data class Section(val title: String) : Row
    private data class Entry(val e: CollectEntry) : Row

    private var rows: List<Row> = emptyList()
    var itemsTitle = ""
    var unboundTitle = ""
    var current: String? = null

    fun submit(withItem: List<CollectEntry>, unbound: List<CollectEntry>) {
        val r = ArrayList<Row>(withItem.size + unbound.size + 2)
        if (withItem.isNotEmpty()) { r += Section(itemsTitle); withItem.forEach { r += Entry(it) } }
        if (unbound.isNotEmpty()) { r += Section(unboundTitle); unbound.forEach { r += Entry(it) } }
        rows = r
        notifyDataSetChanged()
    }

    override fun getItemCount() = rows.size
    override fun getItemViewType(position: Int) = if (rows[position] is Section) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        val v = inf.inflate(if (viewType == 0) R.layout.item_section else R.layout.item_collect_row, parent, false)
        return object : RecyclerView.ViewHolder(v) {}
    }

    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Section -> (h.itemView as TextView).text = row.title
            is Entry -> {
                val e = row.e
                val v = h.itemView
                v.findViewById<TextView>(R.id.name).text = e.itemName ?: shortCode(e.value)
                v.findViewById<TextView>(R.id.chip).text = CodeInput.typeLabel(e.type)
                v.findViewById<TextView>(R.id.code).text = if (e.itemName != null) e.value else ""
                v.findViewById<TextView>(R.id.qty).text = Qty.show(e.count, e.unit)
                if (e.value == current) v.setBackgroundResource(R.drawable.row_current) else v.background = null
            }
        }
    }
}
