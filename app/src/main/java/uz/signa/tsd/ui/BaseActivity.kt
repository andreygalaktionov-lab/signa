package uz.signa.tsd.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import uz.signa.tsd.App
import uz.signa.tsd.R
import uz.signa.tsd.data.Repository
import uz.signa.tsd.i18n.Session
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.scan.ScanCode
import uz.signa.tsd.scan.ScannerInput

/**
 * Общее для экранов: язык и размер текста (Settings.wrap), слой сканера (рассылки + «клавиатура»), отступы под
 * системные панели (targetSdk 36 — окно всегда edge-to-edge). Экраны — классические View (замер пробника).
 */
abstract class BaseActivity : ComponentActivity(), ScannerInput.Sink {
    protected lateinit var scanner: ScannerInput
    protected val repo: Repository get() = App.instance.repo

    /** Экран требует входа: без сессии — на экран PIN. */
    protected open val needsSession = true
    protected var session: Session? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Settings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        scanner = ScannerInput(this, this)
        session = Settings.session(this)
        if (needsSession && session == null) {
            startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        scanner.resume()
    }

    override fun onPause() {
        scanner.pause()
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (scanner.dispatchKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onScan(code: ScanCode) {}

    /**
     * Отступы под системные панели: шапка (тёмная) получает верхний отступ — под строкой состояния тот же цвет;
     * без шапки — корень. Значки строки состояния — светлые на тёмной шапке.
     */
    protected fun applyInsets(root: View, header: View?, lightStatusBar: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = lightStatusBar
        val hl = header?.paddingLeft ?: 0
        val ht = header?.paddingTop ?: 0
        val hr = header?.paddingRight ?: 0
        val hb = header?.paddingBottom ?: 0
        val rl = root.paddingLeft
        val rt = root.paddingTop
        val rr = root.paddingRight
        val rb = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            if (header != null) {
                header.setPadding(hl, ht + bars.top, hr, hb)
                v.setPadding(rl + bars.left, rt, rr + bars.right, rb + bars.bottom)
            } else {
                v.setPadding(rl + bars.left, rt + bars.top, rr + bars.right, rb + bars.bottom)
            }
            insets
        }
    }

    /** Диалог «Размер текста»: 4 ступени, применяется сразу (экран пересоздаётся). */
    protected fun showTextSizeDialog() {
        val items = arrayOf(getString(R.string.text_size_s), getString(R.string.text_size_m), getString(R.string.text_size_l), getString(R.string.text_size_xl))
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_text_size)
            .setSingleChoiceItems(items, Settings.textScaleIndex(this)) { d, which ->
                Settings.setTextScaleIndex(this, which)
                d.dismiss()
                recreate()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
