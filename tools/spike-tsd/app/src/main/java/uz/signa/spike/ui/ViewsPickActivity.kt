package uz.signa.spike.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import uz.signa.spike.R
import uz.signa.spike.scan.Gs
import uz.signa.spike.metrics.Metrics

/** Экран отбора на классических View (RecyclerView). */
class ViewsPickActivity : PickActivityBase() {
    override val uiName = Metrics.UI_VIEWS

    private lateinit var header: LinearLayout
    private lateinit var title: TextView
    private lateinit var qty: TextView
    private lateinit var done: TextView
    private lateinit var burst: TextView
    private lateinit var burstButton: Button
    private lateinit var list: RecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private val adapter = LineAdapter()

    /** seq, применённый к View; кадр, нарисованный после применения, его и показывает. */
    private var appliedSeq = 0L
    private var appliedLoaded = false

    private val drawListener = ViewTreeObserver.OnDrawListener { onFrameDrawn(appliedSeq, appliedLoaded) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pick_views)
        findViewById<View>(R.id.root).padForSystemBars()
        header = findViewById(R.id.header)
        title = findViewById(R.id.header_title)
        qty = findViewById(R.id.header_qty)
        done = findViewById(R.id.header_done)
        burst = findViewById(R.id.header_burst)
        burstButton = findViewById(R.id.burst_button)
        list = findViewById(R.id.list)
        layoutManager = LinearLayoutManager(this)
        list.layoutManager = layoutManager
        list.adapter = adapter
        list.itemAnimator = null // как LazyColumn без animateItem: без анимаций перемещения
        burstButton.setOnClickListener {
            toggleBurst()
            burstButton.setText(if (burstIndex >= 0) R.string.btn_burst_stop else R.string.btn_burst)
        }
        title.setText(R.string.loading)
        // OnDrawListener вызывается при отрисовке дерева, после layout этого кадра (адаптер уже применён).
        window.decorView.viewTreeObserver.addOnDrawListener(drawListener)
    }

    override fun onDestroy() {
        val vto = window.decorView.viewTreeObserver
        if (vto.isAlive) vto.removeOnDrawListener(drawListener)
        super.onDestroy()
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun render(state: PickState, change: Change?) {
        val first = adapter.items.isEmpty()
        adapter.items = state.lines
        when {
            first -> adapter.notifyDataSetChanged()
            change == null -> {}
            change.oldIndex == change.newIndex -> adapter.notifyItemChanged(change.newIndex)
            else -> {
                adapter.notifyItemMoved(change.oldIndex, change.newIndex)
                adapter.notifyItemChanged(change.newIndex)
            }
        }
        val last = state.last
        val (bg, fg) = when {
            last == null -> 0xFFFFFFFF.toInt() to 0xFF000000.toInt()
            last.error -> 0xFFFFEBEE.toInt() to 0xFFB71C1C.toInt()
            last.dup -> 0xFFFFF3E0.toInt() to 0xFFE65100.toInt()
            else -> 0xFFE8F5E9.toInt() to 0xFF1B5E20.toInt()
        }
        header.setBackgroundColor(bg)
        title.setTextColor(fg)
        qty.setTextColor(fg)
        title.text = when {
            last == null -> getString(R.string.header_ready)
            last.line == null -> getString(R.string.header_unknown, Gs.visible(last.code))
            last.dup -> getString(R.string.header_dup, last.line.name)
            else -> last.line.name
        }
        if (last?.line != null) {
            qty.visibility = View.VISIBLE
            qty.text = getString(R.string.qty_format, last.line.fact, last.line.plan)
        } else qty.visibility = View.GONE
        done.text = getString(R.string.done_format, state.done, state.lines.size)
        if (change != null && last?.line?.done == false) layoutManager.scrollToPosition(change.newIndex)
        appliedSeq = state.seq
        appliedLoaded = state.loaded
    }

    override fun renderBurst(text: String?) {
        burst.visibility = if (text == null) View.GONE else View.VISIBLE
        burst.text = text
        burstButton.setText(if (burstIndex >= 0) R.string.btn_burst_stop else R.string.btn_burst)
    }

    private class LineAdapter : RecyclerView.Adapter<LineAdapter.VH>() {
        var items: List<LineUi> = emptyList()

        init {
            setHasStableIds(true)
        }

        override fun getItemCount() = items.size
        override fun getItemId(position: Int) = items[position].id.toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_line, parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val l = items[position]
            val ctx = holder.itemView.context
            holder.itemView.setBackgroundColor(if (l.done) 0xFFC8E6C9.toInt() else 0xFFFFFFFF.toInt())
            holder.name.text = l.name
            holder.sub.text = ctx.getString(R.string.line_sub_format, l.article, l.barcode)
            holder.qty.text = ctx.getString(R.string.qty_format, l.fact, l.plan)
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.name)
            val sub: TextView = v.findViewById(R.id.sub)
            val qty: TextView = v.findViewById(R.id.qty)
        }
    }
}
