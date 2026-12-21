package uz.signa.tsd.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import uz.signa.tsd.BuildConfig
import uz.signa.tsd.R
import uz.signa.tsd.metrics.Metrics

/**
 * Замеры (как «Результаты» пробника): скан → экран и запись в базу, p50/p95/max против бюджета 100 мс.
 * «Тест: 2000 сканов» открывает инвентаризацию и прогоняет пачку тем же путём (фильтр → база → экран → звук).
 */
class DebugActivity : BaseActivity() {
    private lateinit var report: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        setContentView(R.layout.activity_debug)
        val header = Header(this)
        applyInsets(findViewById(R.id.root), header.root, lightStatusBar = false)
        header.backTo(this)
        header.title.setText(R.string.debug_title)
        header.sub.text = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
        header.more.visibility = View.GONE
        report = findViewById(R.id.report)
        findViewById<View>(R.id.burst).setOnClickListener {
            startActivity(Intent(this, InventoryActivity::class.java).putExtra(InventoryActivity.EXTRA_BURST, 2000))
        }
        findViewById<View>(R.id.reset_metrics).setOnClickListener { Metrics.reset(); render() }
        findViewById<View>(R.id.share).setOnClickListener {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text()), null))
        }
        findViewById<View>(R.id.reset_demo).setOnClickListener {
            repo.run({ repo.resetDemo() }) { Toast.makeText(this, R.string.debug_demo_reset_done, Toast.LENGTH_SHORT).show() }
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun text(): String {
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val head = "Signa ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${if (debuggable) "DEBUG BUILD - numbers not valid" else "release"}\n" +
            "${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        return Metrics.report(head)
    }

    private fun render() {
        report.text = text()
    }
}
