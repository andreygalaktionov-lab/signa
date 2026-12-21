package uz.signa.tsd.data

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** PIN — PBKDF2-HMAC-SHA256 («pbkdf2$<итераций>$<соль base64>$<хеш base64>», data-model.md: pin_hash PBKDF2). */
object Pin {
    private const val ITERATIONS = 20_000

    fun hash(pin: String, iterations: Int = ITERATIONS, salt: ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }): String {
        val h = derive(pin, salt, iterations)
        val b = Base64.getEncoder()
        return "pbkdf2\$$iterations\$${b.encodeToString(salt)}\$${b.encodeToString(h)}"
    }

    fun verify(pin: String, stored: String): Boolean {
        val p = stored.split('$')
        if (p.size != 4 || p[0] != "pbkdf2") return false
        val it = p[1].toIntOrNull() ?: return false
        val d = Base64.getDecoder()
        val salt = try { d.decode(p[2]) } catch (e: IllegalArgumentException) { return false }
        val expected = try { d.decode(p[3]) } catch (e: IllegalArgumentException) { return false }
        return MessageDigest.isEqual(derive(pin, salt, it), expected)
    }

    fun badgeHash(code: String): String =
        MessageDigest.getInstance("SHA-256").digest(code.trim().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}
