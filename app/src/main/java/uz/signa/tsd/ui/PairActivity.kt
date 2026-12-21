package uz.signa.tsd.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import uz.signa.tsd.BuildConfig
import uz.signa.tsd.R
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.net.ApiClient
import uz.signa.tsd.net.KeystoreKey
import uz.signa.tsd.net.PairingQr
import uz.signa.tsd.scan.ScanCode
import uz.signa.tsd.sync.Conn
import uz.signa.tsd.sync.ConnInfo
import uz.signa.tsd.sync.NetLoop
import uz.signa.tsd.sync.SyncEngine
import uz.signa.tsd.sync.SyncWorker
import java.util.concurrent.Executors

/**
 * Подключение к службе (ADR-0005): QR из панели (сканер ТСД или камера) → ключ P-256 в Android Keystore → pair по
 * адресам из QR с закреплением сертификата по отпечатку → устройство запомнено, демо-данные удалены → первая
 * синхронизация (пользователи, задания, справочник) → вход по PIN. Сеть — на своём потоке.
 */
class PairActivity : BaseActivity() {
    override val needsSession = false

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "signa-pair") }
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    @Volatile private var busy = false

    private val camera = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) r.data?.let { CameraActivity.codes(it).firstOrNull()?.let { c -> handle(c.text) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pair)
        val header = Header(this)
        applyInsets(findViewById(R.id.root), header.root, lightStatusBar = false)
        header.backTo(this)
        header.title.setText(R.string.pair_title)
        header.sub.text = getString(R.string.version_fmt, BuildConfig.VERSION_NAME)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        findViewById<View>(R.id.camera).setOnClickListener { if (!busy) camera.launch(CameraActivity.intent(this, group = false, target = 0)) }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    override fun onScan(code: ScanCode) = handle(code.text)

    private fun handle(text: String) {
        if (busy) return
        val qr = PairingQr.parse(text) ?: run { show(getString(R.string.pair_not_qr), error = true); return }
        busy = true
        progress.visibility = View.VISIBLE
        show(getString(R.string.pair_connecting_fmt, qr.hosts.joinToString(", ")), error = false)
        val app = applicationContext
        worker.execute {
            val r = runCatching {
                val key = KeystoreKey.create()
                val api = ApiClient(qr.hosts, qr.fingerprint, null, key, Conn.seqSource(app))
                val reply = api.pair(qr.code, "${Build.MANUFACTURER} ${Build.MODEL}".trim(), Build.VERSION.RELEASE.orEmpty(), BuildConfig.VERSION_NAME)
                val name = reply.optString("name")
                // Демо-данные и прежняя копия — прочь; номер события устройства сохраняется.
                repo.onDb { repo.wipe() }
                Conn.save(app, ConnInfo(api.deviceUuid!!, name, listOf(api.activeHost) + qr.hosts.filter { it != api.activeHost }, qr.fingerprint))
                Settings.setSession(app, null)
                NetLoop.reset()
                runOnUiThread { show(getString(R.string.pair_syncing, name), error = false) }
                runCatching {
                    SyncEngine(api, repo).run("base")
                    SyncEngine(api, repo).run("catalog")
                }
                SyncWorker.schedule(app)
                name
            }
            runOnUiThread {
                busy = false
                progress.visibility = View.INVISIBLE
                r.onSuccess {
                    show(getString(R.string.pair_ready), error = false)
                    NetLoop.syncNow()
                    startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
                    finish()
                }
                r.onFailure { e ->
                    KeystoreKey.delete()
                    show(getString(R.string.pair_failed_fmt, MessageText.of(this, e)), error = true)
                }
            }
        }
    }

    private fun show(text: String, error: Boolean) {
        status.text = text
        status.setTextColor(getColor(if (error) R.color.amber else R.color.ink))
    }
}
