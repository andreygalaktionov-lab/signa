package uz.signa.tsd.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import uz.signa.tsd.BuildConfig
import uz.signa.tsd.R
import uz.signa.tsd.data.PinMatch
import uz.signa.tsd.data.UserEntity
import uz.signa.tsd.sync.Conn
import uz.signa.tsd.sync.NetState
import uz.signa.tsd.i18n.Session
import uz.signa.tsd.i18n.Settings
import uz.signa.tsd.scan.ScanCode

/**
 * Макет 1: вход по PIN (4–6 цифр, экранная или аппаратная клавиатура) или скан бейджа. Проверка — PBKDF2 на потоке базы,
 * без сети. Не подключено к службе — демо-пользователи и ссылка «Подключить к службе»; подключено — пользователи из sync.
 */
class LoginActivity : BaseActivity() {
    override val needsSession = false

    private val pin = StringBuilder()
    private lateinit var dots: LinearLayout
    private lateinit var error: TextView
    private var checking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (session != null) {
            openOperations()
            return
        }
        setContentView(R.layout.activity_login)
        applyInsets(findViewById(R.id.root), null, lightStatusBar = true)
        dots = findViewById(R.id.dots)
        error = findViewById(R.id.error)
        findViewById<TextView>(R.id.version).text = getString(R.string.version_fmt, BuildConfig.VERSION_NAME)
        setupLangs()
        setupKeypad()
        renderDots(false)
        setupServer()
        // Не подключён — сразу экран «отсканируйте QR из панели»; «Назад» оставляет демо-режим.
        if (!paired && savedInstanceState == null) startActivity(Intent(this, PairActivity::class.java))
    }

    private fun setupServer() {
        val status = findViewById<TextView>(R.id.server_status)
        val info = Conn.info(this)
        if (info == null) {
            status.text = getString(R.string.server_demo) + "\n" + getString(R.string.pair_link)
            status.setTextColor(getColor(R.color.blue))
            status.setOnClickListener { startActivity(Intent(this, PairActivity::class.java)) }
            repo.run({ repo.ensureSeeded() }) {}
        } else {
            status.text = getString(R.string.server_paired_fmt, info.deviceName, info.hosts.first())
            status.setOnClickListener(null)
            checkUsers()
        }
    }

    private fun checkUsers() {
        repo.run({ repo.userCount() }) { r ->
            if (r.getOrDefault(0) == 0 && pin.isEmpty() && !checking) error.text = getString(R.string.login_no_users)
        }
    }

    override fun onNetState(s: NetState) {
        super.onNetState(s)
        if (paired) checkUsers()
    }

    private fun setupLangs() {
        val current = Settings.lang(this)
        val ids = mapOf("ru" to R.id.lang_ru, "uz" to R.id.lang_uz, "en" to R.id.lang_en)
        for ((lang, id) in ids) {
            val v = findViewById<TextView>(id)
            val on = lang == current
            v.setBackgroundResource(if (on) R.drawable.seg_on else 0)
            v.setTextColor(getColor(if (on) R.color.white else R.color.ink_2))
            v.setOnClickListener {
                if (lang != Settings.lang(this)) {
                    Settings.setLang(this, lang)
                    recreate()
                }
            }
        }
    }

    private fun setupKeypad() {
        val grid = findViewById<GridLayout>(R.id.keypad)
        val labels = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", ERASE, "0", ENTER)
        val h = (60 * resources.displayMetrics.density).toInt()
        val m = (4 * resources.displayMetrics.density).toInt()
        labels.forEachIndexed { i, key ->
            val b = Button(this, null, 0, when (key) { ENTER -> R.style.Button_Primary; else -> R.style.Button })
            b.text = when (key) { ERASE -> getString(R.string.key_erase); ENTER -> getString(R.string.key_enter); else -> key }
            if (key != ENTER) {
                b.setBackgroundResource(R.drawable.key_bg)
                b.setTextColor(getColor(R.color.ink))
            }
            b.textSize = if (key.length == 1) 24f else 15f
            b.gravity = Gravity.CENTER
            val lp = GridLayout.LayoutParams(GridLayout.spec(i / 3), GridLayout.spec(i % 3, 1f))
            lp.width = 0
            lp.height = h
            lp.setMargins(m, m, m, m)
            b.layoutParams = lp
            b.setOnClickListener {
                when (key) {
                    ERASE -> erase()
                    ENTER -> submit()
                    else -> digit(key[0])
                }
            }
            grid.addView(b)
        }
    }

    private fun renderDots(err: Boolean) {
        dots.removeAllViews()
        val size = (14 * resources.displayMetrics.density).toInt()
        val gap = (9 * resources.displayMetrics.density).toInt()
        for (i in 0 until maxOf(PIN_MIN, pin.length)) {
            val d = ImageView(this)
            d.setImageResource(if (err) R.drawable.dot_err else if (i < pin.length) R.drawable.dot_on else R.drawable.dot_off)
            val lp = LinearLayout.LayoutParams(size, size)
            lp.setMargins(gap, 0, gap, 0)
            dots.addView(d, lp)
        }
    }

    private fun digit(c: Char) {
        if (checking || pin.length >= PIN_LEN) return
        error.text = ""
        pin.append(c)
        renderDots(false)
        if (pin.length == PIN_LEN) submit() // 6 цифр — сразу; 4–5 — по «Войти»
    }

    private fun erase() {
        if (checking || pin.isEmpty()) return
        pin.setLength(pin.length - 1)
        error.text = ""
        renderDots(false)
    }

    private fun submit() {
        if (checking || pin.length < PIN_MIN) return
        val p = pin.toString()
        checking = true
        error.text = getString(R.string.login_checking)
        val demo = !paired
        repo.run({ if (demo) repo.ensureSeeded(); repo.userByPin(p) }) { r ->
            checking = false
            when (val m = r.getOrNull()) {
                is PinMatch.One -> signIn(m.user)
                PinMatch.Ambiguous -> fail(R.string.login_pin_ambiguous)
                else -> fail(R.string.login_wrong_pin)
            }
        }
    }

    /** Скан на экране входа — бейдж пользователя. */
    override fun onScan(code: ScanCode) {
        if (checking) return
        checking = true
        val demo = !paired
        repo.run({ if (demo) repo.ensureSeeded(); repo.userByBadge(code.text) }) { r ->
            checking = false
            val u = r.getOrNull()
            if (u != null) signIn(u) else fail(R.string.login_unknown_badge)
        }
    }

    /** Цифры с аппаратной клавиатуры ТСД (медленный набор человека, см. KeyboardWedge). */
    override fun onKeys(text: String) {
        for (c in text) if (c in '0'..'9') digit(c)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DEL -> { erase(); return true }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { submit(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun fail(msg: Int) {
        pin.setLength(0)
        error.text = getString(msg)
        renderDots(true)
        error.postDelayed({ if (!isFinishing && pin.isEmpty()) renderDots(false) }, 600)
    }

    private fun signIn(u: UserEntity) {
        Settings.setSession(this, Session(u.uuid, u.name, u.role))
        openOperations()
    }

    private fun openOperations() {
        startActivity(Intent(this, OperationsActivity::class.java))
        finish()
    }

    companion object {
        private const val PIN_LEN = 6
        private const val PIN_MIN = 4
        private const val ERASE = "erase"
        private const val ENTER = "enter"
    }
}
