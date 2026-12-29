package uz.signa.tsd.sync

import android.content.Context
import uz.signa.tsd.net.SeqSource

/** Подключение к службе: устройство, адреса, отпечаток сертификата. Одно место — SharedPreferences «signa_conn». */
data class ConnInfo(val deviceUuid: String, val deviceName: String, val hosts: List<String>, val fingerprint: String)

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
        if (hosts.isEmpty()) return null
        return ConnInfo(uuid, pr.getString("device_name", "").orEmpty(), hosts, fp)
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
        p(ctx).edit().remove("device_uuid").remove("device_name").remove("hosts").remove("fp").commit()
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
