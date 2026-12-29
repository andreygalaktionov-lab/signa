package uz.signa.tsd.net

import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Подключение по коду из панели, без QR (ADR-0010). Отпечатка службы у ТСД ещё нет, поэтому сам код не передаётся:
 * обе стороны доказывают, что знают его, подписывая отпечаток увиденного сертификата и ключ ТСД. Чужой компьютер
 * посередине показал бы другой сертификат, и доказательства не сошлись бы.
 */
object PairingCode {
    private const val LENGTH = 10

    /** null — это не код подключения. Правила ввода — как у службы: без регистра, дефисов и пробелов, O→0, I/L→1. */
    fun normalize(text: String): String? = text.uppercase(Locale.ROOT).filter { it != '-' && !it.isWhitespace() }
        .replace('O', '0').replace('I', '1').replace('L', '1')
        .takeIf { it.length == LENGTH && it.all { c -> c in "0123456789ABCDEFGHJKMNPQRSTVWXYZ" } }

    fun deviceProof(code: String, fingerprint: String, publicKey: String) = proof("device", code, fingerprint, publicKey)
    fun serviceProof(code: String, fingerprint: String, publicKey: String) = proof("service", code, fingerprint, publicKey)

    private fun proof(who: String, code: String, fingerprint: String, publicKey: String): String {
        val key = Signer.hex(Signer.sha256(code.toByteArray(Charsets.UTF_8))).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return Signer.hex(mac.doFinal("$who\n$fingerprint\n$publicKey".toByteArray(Charsets.UTF_8)))
    }
}
