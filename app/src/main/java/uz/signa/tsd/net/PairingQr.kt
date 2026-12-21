package uz.signa.tsd.net

import java.net.URLDecoder

/**
 * QR подключения из панели (contracts/tsd-api-v1.md): `signa://pair?v=1&h=<host:port>[,<host:port>…]&c=<код>&fp=<sha256>`.
 * Адресов может быть несколько — ТСД пробует по порядку. fp — SHA-256 сертификата службы (hex), им закрепляется TLS.
 */
data class PairingQr(val hosts: List<String>, val code: String, val fingerprint: String) {
    companion object {
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HOST = Regex("^[A-Za-z0-9.\\-]+:[0-9]{1,5}$|^\\[[0-9A-Fa-f:.]+]:[0-9]{1,5}$")

        /** null — это не QR подключения Signa (или он испорчен). */
        fun parse(text: String): PairingQr? {
            val t = text.trim()
            if (!t.startsWith("signa://pair?", ignoreCase = true)) return null
            val params = HashMap<String, String>()
            for (part in t.substringAfter('?').split('&')) {
                if (part.isEmpty()) continue
                val k = part.substringBefore('=')
                val v = runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrNull() ?: return null
                params[k] = v
            }
            if (params["v"] != null && params["v"] != "1") return null
            val hosts = params["h"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            if (hosts.isEmpty() || hosts.any { !HOST.matches(it) }) return null
            val code = params["c"]?.trim().orEmpty()
            if (code.isEmpty()) return null
            val fp = params["fp"]?.trim()?.lowercase()?.replace(":", "").orEmpty()
            if (!HEX64.matches(fp)) return null
            return PairingQr(hosts, code, fp)
        }
    }
}
