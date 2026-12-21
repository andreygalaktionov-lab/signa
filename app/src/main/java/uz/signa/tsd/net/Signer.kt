package uz.signa.tsd.net

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Locale

/** Ключ устройства ECDSA P-256. На ТСД — Android Keystore (KeystoreKey), в тестах — программный. */
interface DeviceKey {
    /** SubjectPublicKeyInfo (DER) — как PublicKey.getEncoded(). */
    val publicKeySpki: ByteArray

    /** SHA256withECDSA, подпись DER (так отдаёт Android Keystore). */
    fun sign(data: ByteArray): ByteArray
}

class SoftwareKey(private val pair: KeyPair) : DeviceKey {
    override val publicKeySpki: ByteArray get() = pair.public.encoded

    override fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }

    companion object {
        fun generate(): SoftwareKey =
            SoftwareKey(KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair())
    }
}

/**
 * Подпись запроса (contracts/tsd-api-v1.md, ADR-0007 §1):
 * `X-Signa-Sig = base64(ECDSA_P256_SHA256(METHOD \n PATH?QUERY \n SEQ \n hex(sha256(body))))`.
 * PATH?QUERY — ровно как в строке запроса HTTP; METHOD заглавными; hex — нижний регистр; у GET тело пустое.
 * Тот же алгоритм — у службы (DeviceAuth.Canonical) и у эмулятора; общий вектор — SignerTest и Stage4Tests.
 */
object Signer {
    const val DEVICE = "X-Signa-Device"
    const val SEQ = "X-Signa-Seq"
    const val SIG = "X-Signa-Sig"

    fun canonical(method: String, pathAndQuery: String, seq: Long, body: ByteArray): String =
        method.uppercase(Locale.ROOT) + "\n" + pathAndQuery + "\n" + seq + "\n" + hex(sha256(body))

    fun headers(key: DeviceKey, device: String, seq: Long, method: String, pathAndQuery: String, body: ByteArray): Map<String, String> {
        val sig = key.sign(canonical(method, pathAndQuery, seq, body).toByteArray(Charsets.UTF_8))
        return mapOf(DEVICE to device, SEQ to seq.toString(), SIG to Base64.getEncoder().encodeToString(sig))
    }

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
