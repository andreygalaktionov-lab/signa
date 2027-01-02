package uz.signa.tsd.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import uz.signa.tsd.R
import uz.signa.tsd.data.DemoSeed
import uz.signa.tsd.data.Pin
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.net.KeystoreKey
import uz.signa.tsd.scan.ScanCode
import uz.signa.tsd.sync.Conn
import uz.signa.tsd.sync.NetLoop
import uz.signa.tsd.sync.NetState
import uz.signa.tsd.sync.SyncWorker

/**
 * Макет 2: операции. Цифры 1–4 открывают операцию, стрелки меняют выделение, Enter открывает выделенную.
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
        val conn = Conn.info(this)
        header.sub.text = "${session?.name} · ${conn?.deviceName ?: DemoSeed.WAREHOUSE}"
        header.menu(
            R.string.menu_connection to { if (paired) showConnection() else startActivity(Intent(this, PairActivity::class.java)) },
            R.string.menu_text_size to { showTextSizeDialog() },
            R.string.menu_debug to { startActivity(Intent(this, DebugActivity::class.java)) },
        )
        // Отгрузка и приёмка — по документам из 1С: без службы показывать нечего.
        val fromService = listOf<View>(findViewById(R.id.tile_shipment), findViewById(R.id.tile_receipt))
        fromService.forEach { it.visibility = if (paired) View.VISIBLE else View.GONE }
        tiles = listOf<View>(findViewById(R.id.tile_inventory), findViewById(R.id.tile_collect)) + if (paired) fromService else emptyList()
        setupTile(tiles[0], 1, R.string.op_inventory, R.string.op_inventory_desc)
        setupTile(tiles[1], 2, R.string.op_collect, R.string.op_collect_desc)
        tiles.getOrNull(2)?.let { setupTile(it, 3, R.string.op_shipment, R.string.op_shipment_desc) }
        tiles.getOrNull(3)?.let { setupTile(it, 4, R.string.op_receipt, R.string.op_receipt_desc) }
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
        if (!paired) repo.run({ repo.ensureSeeded(); repo.pendingCount() }) { r ->
            sync.text = getString(R.string.sync_pending_fmt, r.getOrDefault(0))
        }
    }

    override fun onNetState(s: NetState) {
        if (!::sync.isInitialized || !paired) return
        sync.text = NetStatusText.of(this, s)
        sync.setTextColor(getColor(if (s.online == false || s.needsPairing || s.lastError != null) R.color.amber else R.color.ink_2))
    }

    /** «Подключение»: служба, устройство, неотправленное; синхронизировать; отключить (PIN администратора). */
    private fun showConnection() {
        val info = Conn.info(this) ?: return
        repo.run({ Pair(repo.pendingCount(), repo.itemCount()) }) { r ->
            val (unsent, items) = r.getOrDefault(Pair(0, 0))
            AlertDialog.Builder(this)
                .setTitle(R.string.menu_connection)
                .setMessage(getString(R.string.conn_info_fmt, info.hosts.joinToString(", "), info.deviceName, unsent, items))
                .setPositiveButton(R.string.conn_sync_now) { _, _ -> NetLoop.syncNow() }
                .setNeutralButton(R.string.conn_unpair) { _, _ -> askAdminPin(unsent) }
                .setNegativeButton(R.string.close, null)
                .show()
        }
    }

    private fun askAdminPin(unsent: Int) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setHint(R.string.conn_unpair_pin)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.conn_unpair)
            .setMessage(getString(R.string.conn_unpair_confirm_fmt, unsent))
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.conn_unpair) { _, _ ->
                val pin = input.text.toString()
                repo.run({ repo.users().any { it.role == "admin" && it.pinHash.isNotEmpty() && Pin.verify(pin, it.pinHash) } }) { ok ->
                    if (ok.getOrDefault(false)) unpair() else Toast.makeText(this, R.string.conn_unpair_denied, Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    /** Отключение: ключ из Keystore, подключение, копия справочников и очередь удаляются; дальше — демо-режим. */
    private fun unpair() {
        repo.run({ repo.wipe() }) {
            Conn.clear(this)
            KeystoreKey.delete()
            SyncWorker.cancel(this)
            NetLoop.reset()
            Settings.setSession(this, null)
            Toast.makeText(this, R.string.conn_unpaired, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }
    }

    private fun setupTile(v: View, op: Int, title: Int, desc: Int) {
        v.findViewById<TextView>(R.id.tile_key).text = op.toString()
        v.findViewById<TextView>(R.id.tile_title).setText(title)
        v.findViewById<TextView>(R.id.tile_desc).setText(desc)
        v.setOnClickListener { open(op, null) }
    }

    private val selected: Int get() = Settings.selectedOp(this).coerceAtMost(tiles.size)

    private fun renderSelection() {
        val sel = selected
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
        if (op > tiles.size) return
        val cls = if (op == 2) CollectActivity::class.java else if (paired) TaskListActivity::class.java else InventoryActivity::class.java
        val i = Intent(this, cls)
        if (op == 3) i.putExtra(InventoryActivity.EXTRA_KIND, uz.signa.tsd.data.Repository.KIND_SHIPMENT)
        if (op == 4) i.putExtra(InventoryActivity.EXTRA_KIND, uz.signa.tsd.data.Repository.KIND_RECEIPT)
        if (scan != null) ScanExtrasIntent.put(i, scan)
        startActivity(i)
    }

    override fun onScan(code: ScanCode) = open(selected, code.copy(source = "routed"))

    override fun onKeys(text: String) {
        when (text.lastOrNull()) {
            '1' -> open(1, null)
            '2' -> open(2, null)
            '3' -> open(3, null)
            '4' -> open(4, null)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val step = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 0 else tiles.size - 2
                Settings.setSelectedOp(this, (selected + step) % tiles.size + 1)
                renderSelection()
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { open(selected, null); return true }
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
