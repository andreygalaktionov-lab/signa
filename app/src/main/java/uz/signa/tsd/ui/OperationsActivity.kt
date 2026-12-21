package uz.signa.tsd.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import uz.signa.tsd.R
import uz.signa.tsd.data.DemoSeed
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.scan.ScanCode

/**
 * Макет 2: операции. Цифры 1/2 открывают операцию, стрелки меняют выделение, Enter открывает выделенную.
 * Скан на этом экране открывает выделенную операцию и сразу применяется там (скан не теряется).
 */
class OperationsActivity : BaseActivity() {
    private lateinit var tiles: List<View>
    private lateinit var sync: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_operations)
        val header = Header(this)
        applyInsets(findViewById(R.id.root), header.root, lightStatusBar = false)
        header.title.setText(R.string.ops_title)
        header.sub.text = "${session?.name} · ${DemoSeed.WAREHOUSE}"
        header.menu(
            R.string.menu_text_size to { showTextSizeDialog() },
            R.string.menu_debug to { startActivity(Intent(this, DebugActivity::class.java)) },
        )
        tiles = listOf(findViewById(R.id.tile_inventory), findViewById(R.id.tile_collect))
        setupTile(tiles[0], 1, R.string.op_inventory, R.string.op_inventory_desc)
        setupTile(tiles[1], 2, R.string.op_collect, R.string.op_collect_desc)
        renderSelection()
        sync = findViewById(R.id.sync_status)
        findViewById<View>(R.id.logout).setOnClickListener {
            Settings.setSession(this, null)
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        repo.run({ repo.ensureSeeded(); repo.pendingCount() }) { r ->
            sync.text = getString(R.string.sync_pending_fmt, r.getOrDefault(0))
        }
    }

    private fun setupTile(v: View, op: Int, title: Int, desc: Int) {
        v.findViewById<TextView>(R.id.tile_key).text = op.toString()
        v.findViewById<TextView>(R.id.tile_title).setText(title)
        v.findViewById<TextView>(R.id.tile_desc).setText(desc)
        v.setOnClickListener { open(op, null) }
    }

    private fun renderSelection() {
        val sel = Settings.selectedOp(this)
        tiles.forEachIndexed { i, v ->
            val on = i + 1 == sel
            v.setBackgroundResource(if (on) R.drawable.tile_selected else R.drawable.tile_normal)
            val key = v.findViewById<TextView>(R.id.tile_key)
            key.setBackgroundResource(if (on) R.drawable.key_badge_blue else R.drawable.key_badge_grey)
            key.setTextColor(getColor(if (on) R.color.white else R.color.ink))
        }
    }

    private fun open(op: Int, scan: ScanCode?) {
        Settings.setSelectedOp(this, op)
        renderSelection()
        val cls = if (op == 1) InventoryActivity::class.java else CollectActivity::class.java
        val i = Intent(this, cls)
        if (scan != null) ScanExtrasIntent.put(i, scan)
        startActivity(i)
    }

    override fun onScan(code: ScanCode) = open(Settings.selectedOp(this), code.copy(source = "routed"))

    override fun onKeys(text: String) {
        when (text.lastOrNull()) {
            '1' -> open(1, null)
            '2' -> open(2, null)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                Settings.setSelectedOp(this, if (Settings.selectedOp(this) == 1) 2 else 1)
                renderSelection()
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { open(Settings.selectedOp(this), null); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}

/** Скан, переданный другому экрану через Intent (скан с экрана операций). */
object ScanExtrasIntent {
    private const val K_TEXT = "uz.signa.tsd.scan.text"
    private const val K_AIM = "uz.signa.tsd.scan.aim"
    private const val K_GS1 = "uz.signa.tsd.scan.gs1"
    private const val K_FORMAT = "uz.signa.tsd.scan.format"
    private const val K_SOURCE = "uz.signa.tsd.scan.source"
    private const val K_T0 = "uz.signa.tsd.scan.t0"

    fun put(i: Intent, c: ScanCode) {
        i.putExtra(K_TEXT, c.text).putExtra(K_AIM, c.aim).putExtra(K_GS1, c.gs1).putExtra(K_FORMAT, c.format)
            .putExtra(K_SOURCE, c.source).putExtra(K_T0, c.t0Nanos)
    }

    fun take(i: Intent): ScanCode? {
        val text = i.getStringExtra(K_TEXT) ?: return null
        val c = ScanCode(text, i.getStringExtra(K_AIM), i.getBooleanExtra(K_GS1, false), i.getStringExtra(K_FORMAT),
            i.getStringExtra(K_SOURCE) ?: "routed", i.getLongExtra(K_T0, 0))
        i.removeExtra(K_TEXT)
        return c
    }
}
