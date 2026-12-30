package uz.signa.tsd.sync

import android.content.Context
import uz.signa.tsd.net.SeqSource

/**
 * Подключение к службе: устройство, адреса, отпечаток сертификата. Одно место — SharedPreferences «signa_conn».
 * [external] — внешний адрес из настроек панели (мобильный интернет), он есть и в [hosts].
 */
data class ConnInfo(val deviceUuid: String, val deviceName: String, val hosts: List<String>, val fingerprint: String, val external: String? = null)

object Conn {
    /** Каждый мёртвый адрес — это ожидание при обрыве, поэтому старые забываются. */
    private const val MAX_HOSTS = 4
    private const val PREFS = "signa_conn"
    /** Номера запросов резервируются блоками: запись в настройки — раз в 1000 запросов, после перезапуска — с конца блока. */
    private const val SEQ_BLOCK = 1000L

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun info(ctx: Context): ConnInfo? {
        val pr = p(ctx)
        val uuid = pr.getString("device_uuid", null) ?: return null
        val hosts = pr.getString("hosts", "").orEmpty().split(',').filter { it.isNotBlank() }
        val fp = pr.getString("fp", null) ?: return null
        val ext = pr.getString("external", null)?.takeIf { it.isNotBlank() }
        val all = withExternal(hosts, ext)
        if (all.isEmpty()) return null
        return ConnInfo(uuid, pr.getString("device_name", "").orEmpty(), all, fp, ext)
    }

    /** Внешний адрес — после адресов склада, если только он не ответил последним (тогда он уже первый в списке). */
    fun withExternal(hosts: List<String>, external: String?): List<String> =
        if (external == null || external in hosts) hosts else hosts + external

    /** Внешний адрес из настроек службы (пусто — убрали): прежний забывается, чтобы не ждать его при обрывах. */
    fun setExternal(ctx: Context, address: String?) {
        val pr = p(ctx)
        val next = address?.trim()?.takeIf { it.isNotEmpty() }
        val old = pr.getString("external", null)
        if (old == next) return
        val hosts = pr.getString("hosts", "").orEmpty().split(',').filter { it.isNotBlank() && it != old }
        pr.edit().putString("external", next).putString("hosts", hosts.ifEmpty { listOfNotNull(old) }.joinToString(",")).apply()
    }

    fun paired(ctx: Context): Boolean = info(ctx) != null

    fun save(ctx: Context, info: ConnInfo) {
        p(ctx).edit().putString("device_uuid", info.deviceUuid).putString("device_name", info.deviceName)
            .putString("hosts", info.hosts.joinToString(",")).putString("fp", info.fingerprint).commit()
    }

    /** Рабочий адрес — первым: следующий запуск начнёт с него. */
    fun rememberHost(ctx: Context, host: String) {
        val i = info(ctx) ?: return
        if (i.hosts.first() == host) return
        p(ctx).edit().putString("hosts", (listOf(host) + i.hosts.filter { it != host }).take(MAX_HOSTS).joinToString(",")).apply()
    }

    /** Отключение: устройство и адреса забываются; счётчик запросов — нет (он монотонен для приложения). */
    fun clear(ctx: Context) {
        p(ctx).edit().remove("device_uuid").remove("device_name").remove("hosts").remove("fp").remove("external").commit()
    }

    fun seqSource(ctx: Context): SeqSource {
        val pr = p(ctx)
        var reserved = pr.getLong("seq_reserved", 0)
        var current = reserved
        return SeqSource {
            synchronized(this) {
                current++
                if (current > reserved) {
                    reserved = current + SEQ_BLOCK
                    pr.edit().putLong("seq_reserved", reserved).commit()
                }
                current
            }
        }
    }
}
