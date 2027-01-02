package uz.signa.tsd.i18n

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** Вошедший пользователь (сессия переживает смерть процесса: счёт не прерывается входом заново). */
data class Session(val userUuid: String, val name: String, val role: String)

/**
 * Настройки устройства — одно место: язык интерфейса (выбор приложения, не системы, ADR-0003; по умолчанию ru),
 * размер текста (4 ступени), выбранная операция и сессия. SharedPreferences: читаются синхронно, пишутся apply().
 */
object Settings {
    private const val PREFS = "signa"
    val LANGS = listOf("ru", "uz", "en")
    /** Множитель размера текста (настройка «Размер текста»): мелкий, обычный, крупный, очень крупный. */
    val TEXT_SCALES = floatArrayOf(0.88f, 1f, 1.15f, 1.3f)

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lang(ctx: Context): String = p(ctx).getString("lang", "ru").takeIf { it in LANGS } ?: "ru"
    fun setLang(ctx: Context, lang: String) = p(ctx).edit().putString("lang", lang).apply()

    fun textScaleIndex(ctx: Context): Int = p(ctx).getInt("text_scale", 1).coerceIn(0, TEXT_SCALES.size - 1)
    fun setTextScaleIndex(ctx: Context, i: Int) = p(ctx).edit().putInt("text_scale", i).apply()

    /** 1 — инвентаризация, 2 — сбор штрихкодов, 3 — отгрузка. */
    fun selectedOp(ctx: Context): Int = p(ctx).getInt("op", 1).coerceIn(1, 3)
    fun setSelectedOp(ctx: Context, op: Int) = p(ctx).edit().putInt("op", op).apply()

    /** «Вводить количество после скана» — выбор кладовщика, отдельно для каждой операции; по умолчанию +1 за скан. */
    fun askQty(ctx: Context, op: String): Boolean = p(ctx).getBoolean("ask_qty_$op", false)
    fun setAskQty(ctx: Context, op: String, on: Boolean) = p(ctx).edit().putBoolean("ask_qty_$op", on).apply()

    fun session(ctx: Context): Session? {
        val pr = p(ctx)
        val uuid = pr.getString("user_uuid", null) ?: return null
        return Session(uuid, pr.getString("user_name", "").orEmpty(), pr.getString("user_role", "").orEmpty())
    }

    fun setSession(ctx: Context, s: Session?) {
        val e = p(ctx).edit()
        if (s == null) e.remove("user_uuid").remove("user_name").remove("user_role")
        else e.putString("user_uuid", s.userUuid).putString("user_name", s.name).putString("user_role", s.role)
        e.apply()
    }

    /** Контекст экрана с языком приложения и размером текста (поверх системного масштаба шрифта). */
    fun wrap(base: Context): Context {
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(Locale.forLanguageTag(lang(base)))
        cfg.fontScale = cfg.fontScale * TEXT_SCALES[textScaleIndex(base)]
        return base.createConfigurationContext(cfg)
    }
}
