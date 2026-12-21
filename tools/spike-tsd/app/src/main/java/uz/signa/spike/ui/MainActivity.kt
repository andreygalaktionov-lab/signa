package uz.signa.spike.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import uz.signa.spike.App
import uz.signa.spike.BuildConfig
import uz.signa.spike.CrashLog
import uz.signa.spike.R
import uz.signa.spike.camera.CameraActivity
import uz.signa.spike.metrics.Metrics
import uz.signa.spike.report.CrashOutbox
import uz.signa.spike.report.ReportServer
import uz.signa.spike.update.CheckResult
import uz.signa.spike.update.Updater

/** Стартовый экран: язык, переход к экранам замера, холодный старт. */
class MainActivity : AppCompatActivity() {
    private lateinit var coldStart: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedLanguage(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.root).padForSystemBars()

        findViewById<TextView>(R.id.device).text = getString(
            R.string.device_format, Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
        )
        coldStart = findViewById(R.id.cold_start)
        if (BuildConfig.DEBUG) findViewById<View>(R.id.debug_warning).visibility = View.VISIBLE
        showColdStart()

        findViewById<View>(R.id.lang_ru).setOnClickListener { setLanguage("ru") }
        findViewById<View>(R.id.lang_uz).setOnClickListener { setLanguage("uz") }
        findViewById<View>(R.id.lang_en).setOnClickListener { setLanguage("en") }
        findViewById<View>(R.id.pick_compose).setOnClickListener { openPick(ComposePickActivity::class.java) }
        findViewById<View>(R.id.pick_views).setOnClickListener { openPick(ViewsPickActivity::class.java) }
        findViewById<View>(R.id.camera).setOnClickListener { startActivity(Intent(this, CameraActivity::class.java)) }
        findViewById<View>(R.id.diagnostics).setOnClickListener { startActivity(Intent(this, DiagnosticsActivity::class.java)) }
        findViewById<View>(R.id.results).setOnClickListener { startActivity(Intent(this, ResultsActivity::class.java)) }
        findViewById<View>(R.id.report_server).setOnClickListener { startActivity(Intent(this, ReportServerActivity::class.java)) }
        findViewById<View>(R.id.update).setOnClickListener { startActivity(Intent(this, UpdateActivity::class.java)) }
        findViewById<View>(R.id.update_banner).setOnClickListener { startActivity(Intent(this, UpdateActivity::class.java)) }
        findViewById<View>(R.id.reset_fact).setOnClickListener {
            App.instance.repo.executor.execute {
                App.instance.repo.resetFacts()
                runOnUiThread { Toast.makeText(this, R.string.reset_done, Toast.LENGTH_SHORT).show() }
            }
        }

        checkPreviousExit()

        if (App.coldStartPending) {
            App.coldStartPending = false
            measureColdStart()
        }
    }

    override fun onResume() {
        super.onResume()
        showUpdateBanner()
    }

    /**
     * Баннер «Доступна новая версия»: сразу — по запомненному итогу прошлой проверки, затем фоновая проверка
     * version.json (не чаще раза в 10 минут). Экран не ждёт; нет раздачи в настройках — ничего не делает.
     */
    private fun showUpdateBanner() {
        val banner = findViewById<TextView>(R.id.update_banner)
        val base = ReportServer.downloadBase(this)
        if (base == null) {
            banner.visibility = View.GONE
            return
        }
        val cached = Updater.cachedAvailable(this, base)
        if (cached == null) banner.visibility = View.GONE
        else { banner.text = getString(R.string.upd_banner, cached.second); banner.visibility = View.VISIBLE }
        Updater.checkInBackgroundIfDue(this, base) { r ->
            if (isDestroyed) return@checkInBackgroundIfDue
            when (r) {
                is CheckResult.Available -> {
                    banner.text = getString(R.string.upd_banner, r.info.versionName)
                    banner.visibility = View.VISIBLE
                }
                is CheckResult.UpToDate -> banner.visibility = View.GONE
                is CheckResult.Failed -> {} // нет сети — баннер как был
            }
        }
    }

    /** Холодный старт: от старта процесса до первой отрисовки этого экрана. */
    private fun measureColdStart() {
        val decor = window.decorView
        var done = false
        val listener = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                if (done) return
                done = true
                val now = SystemClock.elapsedRealtime()
                Metrics.coldStartMs = now - Process.getStartElapsedRealtime()
                if (Build.VERSION.SDK_INT >= 33) Metrics.coldStartRequestedMs = now - Process.getStartRequestedElapsedRealtime()
                val self = this
                // Снимать слушатель внутри onDraw нельзя — после кадра.
                decor.post {
                    decor.viewTreeObserver.removeOnDrawListener(self)
                    reportFullyDrawn()
                    showColdStart()
                }
            }
        }
        decor.viewTreeObserver.addOnDrawListener(listener)
    }

    /** Прошлый запуск упал — красная плашка (причина, описание) и запись в отчёт. Один раз за процесс, в фоне. */
    private fun checkPreviousExit() {
        val banner = findViewById<TextView>(R.id.prev_crash)
        Metrics.previousExit?.let { banner.text = getString(R.string.prev_crash, it.lineSequence().first()); banner.visibility = View.VISIBLE }
        if (App.previousExitChecked) return
        App.previousExitChecked = true
        val app = applicationContext
        Thread({
            val p = CrashLog.readPrevious(app)
            // Падение — в очередь отправки; очередь (и прежние неотправленные) уходит в фоне, если сервер настроен.
            if (p != null) CrashOutbox.enqueue(app, p.details)
            CrashOutbox.flushAsync(app)
            if (p == null) return@Thread
            runOnUiThread {
                Metrics.previousExit = p.details
                banner.text = getString(R.string.prev_crash, p.banner)
                banner.visibility = View.VISIBLE
            }
        }, "prev-exit").start()
    }

    private fun showColdStart() {
        val ms = Metrics.coldStartMs
        coldStart.text = if (ms == null) getString(R.string.cold_start_none) else getString(R.string.cold_start_format, ms)
    }

    private fun openPick(cls: Class<*>) {
        startActivity(Intent(this, cls).putExtra(PickActivityBase.EXTRA_T0, SystemClock.elapsedRealtimeNanos()))
    }

    private fun setLanguage(tag: String) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LANG, tag).apply()
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }

    companion object {
        private const val PREFS = "spike"
        private const val KEY_LANG = "lang"

        /**
         * Язык приложения — свой выбор (по умолчанию ru), не язык системы. Ставится до super.onCreate первого экрана:
         * на API < 33 AppCompat хранит выбор сам, но читает его асинхронно, поэтому источник истины — свои настройки.
         */
        fun applySavedLanguage(ctx: Context) {
            val want = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LANG, "ru") ?: "ru"
            if (AppCompatDelegate.getApplicationLocales().toLanguageTags() != want) {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(want))
            }
        }
    }
}
