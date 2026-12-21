package uz.signa.spike.camera

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import uz.signa.spike.R
import uz.signa.spike.scan.Gs
import uz.signa.spike.scan.Gs1
import uz.signa.spike.scan.LineIndex
import uz.signa.spike.ui.ReportIo
import uz.signa.spike.ui.padForSystemBars
import java.util.Locale

/** Список кодов последней групповой сессии: число, время, метрики; копировать и поделиться текстом (GS → ␝). */
class CameraResultActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera_result)
        findViewById<View>(R.id.root).padForSystemBars()
        val codes = CameraResults.codes
        val s = CameraResults.session
        val seconds = String.format(Locale.ROOT, "%.1f", (s?.totalMs ?: 0) / 1000.0)
        val summary = getString(R.string.cam_result_summary, codes.size, seconds, s?.engine ?: "-")
        findViewById<TextView>(R.id.summary).text = summary
        val text = buildText(summary, codes, s?.describe())
        findViewById<TextView>(R.id.list).text = text

        findViewById<View>(R.id.copy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("codes", codes.joinToString("\n") { Gs.visible(it, Gs.GS_MARK) }))
            Toast.makeText(this, R.string.cam_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.share).setOnClickListener { ReportIo.share(this, getString(R.string.cam_result_title), text) }
        findViewById<View>(R.id.back).setOnClickListener { finish() }
    }

    private fun buildText(summary: String, codes: List<String>, metrics: String?): String {
        val b = StringBuilder()
        b.append(summary).append('\n')
        if (metrics != null) b.append(metrics).append('\n')
        b.append('\n')
        for ((i, c) in codes.withIndex()) {
            b.append(String.format(Locale.ROOT, "%3d  ", i + 1)).append(Gs.visible(c, Gs.GS_MARK)).append('\n')
            if (LineIndex.isMarking(c)) b.append("     ").append(Gs1.describe(c)).append('\n')
        }
        return b.toString()
    }
}
