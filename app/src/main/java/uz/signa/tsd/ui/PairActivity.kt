package uz.signa.tsd.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import uz.signa.tsd.BuildConfig
import uz.signa.tsd.R
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.net.ApiClient
import uz.signa.tsd.net.DeviceKey
import uz.signa.tsd.net.KeystoreKey
import uz.signa.tsd.net.OfflineException
import uz.signa.tsd.net.PairingCode
import uz.signa.tsd.net.PairingQr
import uz.signa.tsd.net.ServiceFinder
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
        findViewById<View>(R.id.manual).setOnClickListener { if (!busy) askCode() }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    override fun onScan(code: ScanCode) = handle(code.text)

    private fun handle(text: String) {
        if (busy) return
        val qr = PairingQr.parse(text) ?: run { show(getString(R.string.pair_not_qr), error = true); return }
        connect(getString(R.string.pair_connecting_fmt, qr.hosts.joinToString(", "))) { key ->
            val api = ApiClient(qr.hosts, qr.fingerprint, null, key, Conn.seqSource(applicationContext))
            val reply = api.pair(qr.code, model, Build.VERSION.RELEASE.orEmpty(), BuildConfig.VERSION_NAME)
            Paired(api, ConnInfo(api.deviceUuid!!, reply.optString("name"), listOf(api.activeHost) + qr.hosts.filter { it != api.activeHost }, qr.fingerprint))
        }
    }

    /** Запасной путь, когда QR не сканируется: код с того же экрана панели, службу ТСД находит в сети сам. */
    private fun askCode() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            textSize = 24f
            hint = "XXXXX-XXXXX"
        }
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, 0, pad, 0); addView(field) }
        val d = AlertDialog.Builder(this).setTitle(R.string.pair_code_title).setMessage(R.string.pair_code_hint).setView(box)
            .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.pair_code_ok, null).create()
        d.show()
        field.requestFocus()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val code = PairingCode.normalize(field.text.toString())
            if (code == null) field.error = getString(R.string.pair_code_bad) else { d.dismiss(); byCode(code) }
        }
    }

    private fun byCode(code: String) = connect(getString(R.string.pair_searching)) { key ->
        val found = ServiceFinder.find(ServiceFinder.DEFAULT_PORT, null)
        var last: Throwable = OfflineException("no service in the network")
        for (f in found) {
            val api = ApiClient(listOf(f.host), f.fingerprint, null, key, Conn.seqSource(applicationContext))
            // Чужая программа на этом порту или вторая служба в сети — пробуем следующую.
            runCatching { api.pairByProof(code, model, Build.VERSION.RELEASE.orEmpty(), BuildConfig.VERSION_NAME) }
                .onSuccess { return@connect Paired(api, ConnInfo(api.deviceUuid!!, it.optString("name"), listOf(f.host), f.fingerprint)) }
                .onFailure { if (last is OfflineException) last = it }
        }
        throw last
    }

    private class Paired(val api: ApiClient, val info: ConnInfo)

    private val model: String get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun connect(message: String, pair: (DeviceKey) -> Paired) {
        busy = true
        progress.visibility = View.VISIBLE
        show(message, error = false)
        val app = applicationContext
        worker.execute {
            val r = runCatching {
                val paired = pair(KeystoreKey.create())
                val api = paired.api
                val name = paired.info.deviceName
                // Демо-данные и прежняя копия — прочь; номер события устройства сохраняется.
                repo.onDb { repo.wipe() }
                Conn.save(app, paired.info)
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
