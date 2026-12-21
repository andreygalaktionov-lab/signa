package uz.signa.spike.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import uz.signa.spike.BuildConfig
import uz.signa.spike.R
import uz.signa.spike.report.ReportServer
import uz.signa.spike.update.ApkInstaller
import uz.signa.spike.update.CheckResult
import uz.signa.spike.update.DownloadResult
import uz.signa.spike.update.InstallResult
import uz.signa.spike.update.UpdateError
import uz.signa.spike.update.UpdateInfo
import uz.signa.spike.update.UpdateUrls
import uz.signa.spike.update.Updater
import java.io.File
import java.util.Locale

/**
 * Обновление из раздачи (адрес — из QR «SIGNA-DEV|…»): проверка version.json при открытии, «Скачать и установить» —
 * загрузка в кэш с прогрессом, проверка размера и SHA-256, установка сессией PackageInstaller. Экран не ждёт сети.
 */
class UpdateActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var install: Button
    private lateinit var recheck: Button
    private lateinit var cancel: Button

    private var available: UpdateInfo? = null
    private var download: Updater.Cancel? = null
    /** Ушли в настройки за разрешением — по возвращении продолжить, если дали. */
    private var waitingPermission = false

    private val settings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { onPermissionReturn() }

    private val installListener: (InstallResult) -> Unit = { r -> runOnUiThread { onInstall(r) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_update)
        findViewById<View>(R.id.root).padForSystemBars()
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        install = findViewById(R.id.install)
        recheck = findViewById(R.id.recheck)
        cancel = findViewById(R.id.cancel)
        findViewById<TextView>(R.id.installed).text =
            getString(R.string.upd_installed, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        waitingPermission = savedInstanceState?.getBoolean(S_WAIT) ?: false

        recheck.setOnClickListener { check() }
        install.setOnClickListener { startInstall() }
        cancel.setOnClickListener { download?.cancel() }
        findViewById<View>(R.id.settings).setOnClickListener { startActivity(Intent(this, ReportServerActivity::class.java)) }

        ApkInstaller.listener = installListener
        check()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(S_WAIT, waitingPermission)
    }

    override fun onDestroy() {
        if (ApkInstaller.listener === installListener) ApkInstaller.listener = null
        download?.cancel()
        super.onDestroy()
    }

    private fun base(): String? = ReportServer.downloadBase(this)

    private fun check() {
        val base = base()
        findViewById<TextView>(R.id.source).text =
            if (base == null) getString(R.string.upd_state_none) else getString(R.string.upd_state_set, UpdateUrls.masked(base))
        available = null
        install.visibility = View.GONE
        progress.visibility = View.GONE
        cancel.visibility = View.GONE
        if (base == null) {
            status.text = getString(R.string.upd_not_configured)
            recheck.isEnabled = false
            return
        }
        recheck.isEnabled = false
        status.text = getString(R.string.upd_checking)
        Updater.checkAsync(this, base) { r ->
            if (isDestroyed) return@checkAsync
            recheck.isEnabled = true
            when (r) {
                is CheckResult.Available -> {
                    available = r.info
                    status.text = availableText(this, r.info)
                    install.visibility = View.VISIBLE
                    install.isEnabled = true
                    if (waitingPermission) onPermissionReturn()
                }
                is CheckResult.UpToDate -> status.text = getString(R.string.upd_up_to_date, r.info.versionName, r.info.versionCode)
                is CheckResult.Failed -> status.text = describe(this, r.error)
            }
        }
    }

    private fun startInstall() {
        val info = available ?: return
        if (!ApkInstaller.canInstall(this)) {
            waitingPermission = true
            status.text = getString(R.string.upd_need_permission)
            try {
                settings.launch(ApkInstaller.unknownSourcesSettingsIntent(this))
            } catch (e: ActivityNotFoundException) {
                waitingPermission = false
                status.text = getString(R.string.upd_no_settings)
            }
            return
        }
        startDownload(info)
    }

    private fun onPermissionReturn() {
        if (!waitingPermission) return
        val info = available ?: return // экран пересоздан — продолжит check()
        waitingPermission = false
        if (ApkInstaller.canInstall(this)) startDownload(info)
        else status.text = getString(R.string.upd_permission_denied)
    }

    private fun startDownload(info: UpdateInfo) {
        val c = Updater.Cancel()
        download = c
        install.isEnabled = false
        recheck.isEnabled = false
        cancel.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.max = 1000
        progress.progress = 0
        status.text = getString(R.string.upd_downloading, mb(0), mb(info.size), 0)
        Updater.downloadAsync(this, info, c, { done, total ->
            if (isDestroyed) return@downloadAsync
            val pct = if (total > 0) (done * 100 / total).toInt() else 0
            progress.progress = if (total > 0) (done * 1000 / total).toInt() else 0
            status.text = getString(R.string.upd_downloading, mb(done), mb(total), pct)
        }) { r ->
            if (isDestroyed) return@downloadAsync
            download = null
            cancel.visibility = View.GONE
            when (r) {
                is DownloadResult.Ok -> installFile(r.file)
                is DownloadResult.Failed -> {
                    progress.visibility = View.GONE
                    install.isEnabled = true
                    recheck.isEnabled = true
                    status.text = describe(this, r.error)
                }
            }
        }
    }

    private fun installFile(file: File) {
        progress.isIndeterminate = true
        status.text = getString(R.string.upd_installing)
        val app = applicationContext
        Thread({
            val err = try { ApkInstaller.install(app, file); null } catch (t: Throwable) {
                Log.e("signa-update", "install", t)
                "${t.javaClass.simpleName}: ${t.message}"
            }
            if (err != null) runOnUiThread { onInstall(InstallResult.Failed(-1, err)) }
        }, "signa-install").start()
    }

    private fun onInstall(r: InstallResult) {
        if (isDestroyed) return
        if (r != InstallResult.WaitingForUser) {
            progress.visibility = View.GONE
            install.isEnabled = available != null
            recheck.isEnabled = true
        }
        status.text = when (r) {
            InstallResult.WaitingForUser -> getString(R.string.upd_confirm)
            InstallResult.Success -> { Updater.clearCache(this); getString(R.string.upd_installed_ok) }
            InstallResult.Cancelled -> getString(R.string.upd_install_cancelled)
            is InstallResult.Failed -> getString(R.string.upd_install_failed, ApkInstaller.statusName(r.status), r.message.take(200))
        }
    }

    companion object {
        private const val S_WAIT = "waiting_permission"

        fun mb(bytes: Long): String = String.format(Locale.ROOT, "%.1f", bytes / 1_048_576.0)

        fun availableText(ctx: Context, info: UpdateInfo): String {
            val parts = mutableListOf(ctx.getString(R.string.upd_available, info.versionName))
            if (info.label.isNotEmpty()) parts += info.label
            parts += ctx.getString(R.string.upd_size_mb, mb(info.size))
            return parts.joinToString(" · ")
        }

        fun describe(ctx: Context, e: UpdateError): String {
            val text = when (e.kind) {
                UpdateError.Kind.NO_NETWORK -> ctx.getString(R.string.rep_err_no_network)
                UpdateError.Kind.UNKNOWN_HOST -> ctx.getString(R.string.rep_err_host)
                UpdateError.Kind.REFUSED -> ctx.getString(R.string.rep_err_refused)
                UpdateError.Kind.TIMEOUT -> ctx.getString(R.string.rep_err_timeout)
                UpdateError.Kind.TLS -> ctx.getString(R.string.rep_err_tls)
                UpdateError.Kind.NETWORK -> ctx.getString(R.string.rep_err_other)
                UpdateError.Kind.NOT_FOUND -> ctx.getString(R.string.upd_err_404)
                UpdateError.Kind.HTTP -> ctx.getString(R.string.upd_err_http, e.code)
                UpdateError.Kind.BAD_JSON -> ctx.getString(R.string.upd_err_json)
                UpdateError.Kind.SIZE_MISMATCH -> ctx.getString(R.string.upd_err_size)
                UpdateError.Kind.SHA_MISMATCH -> ctx.getString(R.string.upd_err_sha)
                UpdateError.Kind.STORAGE -> ctx.getString(R.string.upd_err_storage)
                UpdateError.Kind.CANCELLED -> ctx.getString(R.string.upd_err_cancelled)
                UpdateError.Kind.OTHER -> ctx.getString(R.string.rep_err_other)
            }
            return if (e.detail.isNotBlank()) "$text\n${e.detail.take(160)}" else text
        }
    }
}
