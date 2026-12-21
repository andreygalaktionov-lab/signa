package uz.signa.spike.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import uz.signa.spike.R
import uz.signa.spike.camera.CameraActivity
import uz.signa.spike.report.CrashOutbox
import uz.signa.spike.report.ReportKind
import uz.signa.spike.report.ReportServer
import uz.signa.spike.report.ReportUrl
import uz.signa.spike.report.SendResult
import uz.signa.spike.scan.Gs

/**
 * Настройка «Сервер отчётов»: QR «SIGNA-REPORT|<url>» — аппаратным сканером (рассылка или клавиатура, общий слой
 * [ScanActivity]), камерой (одиночный режим экрана камеры) или вставкой в поле. «Проверить» шлёт короткий diag.
 */
class ReportServerActivity : ScanActivity() {
    private lateinit var state: TextView
    private lateinit var field: EditText
    private lateinit var reply: TextView
    private lateinit var check: Button
    private lateinit var feedback: Feedback

    private val cameraPick = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val code = r.data?.getStringExtra(CameraActivity.EXTRA_CODE)
        if (r.resultCode == Activity.RESULT_OK && code != null) onCode(code)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_report_server)
        findViewById<View>(R.id.root).padForSystemBars()
        feedback = Feedback(this)
        state = findViewById(R.id.state)
        field = findViewById(R.id.url)
        reply = findViewById(R.id.reply)
        check = findViewById(R.id.check)

        // Сканер-клавиатура, пишущая прямо в поле (поле в фокусе), и вставка текста QR целиком — применяются сразу.
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val t = s?.toString() ?: return
                if (t.contains(ReportUrl.QR_TAG)) ReportUrl.fromQr(t)?.let { apply(it) }
            }
        })
        findViewById<View>(R.id.apply).setOnClickListener {
            val url = ReportUrl.fromInput(field.text.toString())
            if (url == null) showBad(field.text.toString()) else apply(url)
        }
        findViewById<View>(R.id.camera).setOnClickListener {
            cameraPick.launch(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_PICK, true))
        }
        check.setOnClickListener { check() }
        findViewById<View>(R.id.forget).setOnClickListener {
            ReportServer.setUrl(this, null)
            reply.text = ""
            render()
        }
        render()
    }

    override fun onDestroy() {
        feedback.release()
        super.onDestroy()
    }

    /** Поле адреса в фокусе — нажатия идут в поле (ручной ввод, сканер-клавиатура), а не в слой сканера. */
    override fun keyboardWedgeEnabled(): Boolean = !field.hasFocus()

    override fun onScan(code: String, source: String, t0Nanos: Long) = onCode(code)

    private fun onCode(code: String) {
        val url = ReportUrl.fromQr(code)
        if (url == null) {
            feedback.error()
            showBad(code)
        } else {
            feedback.ok()
            apply(url)
        }
    }

    private fun apply(url: String) {
        ReportServer.setUrl(this, url)
        field.setText(url)
        field.clearFocus()
        findViewById<View>(R.id.root).requestFocus()
        reply.text = getString(R.string.rep_saved)
        render()
        CrashOutbox.flushAsync(this) // накопленные падения — сразу на новый сервер
    }

    private fun showBad(text: String) {
        reply.text = getString(R.string.rep_bad_qr, Gs.visible(text.trim()).take(120))
    }

    private fun render() {
        val url = ReportServer.url(this)
        state.text = if (url == null) getString(R.string.rep_state_none)
        else getString(R.string.rep_state_set, ReportUrl.host(url) ?: "?", ReportUrl.masked(url))
        check.isEnabled = url != null
    }

    private fun check() {
        check.isEnabled = false
        reply.text = getString(R.string.rep_sending)
        val text = ReportServer.withHeader(this, ReportKind.DIAG, "connection check from settings\n")
        ReportServer.sendAsync(this, ReportKind.DIAG, { text }) { r ->
            if (isDestroyed) return@sendAsync
            check.isEnabled = ReportServer.url(this) != null
            reply.text = ReportServer.describe(this, r)
            if (r is SendResult.Ok) feedback.ok() else feedback.error()
        }
    }
}
