package uz.signa.tsd.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Ключ устройства в Android Keystore (ADR-0005 п. 2): ECDSA P-256, закрытая часть не покидает Keystore. Служба знает
 * только открытую (SPKI из pair). Отключение от службы удаляет ключ: подключиться снова — только новым QR.
 */
class KeystoreKey private constructor(private val privateKey: PrivateKey, override val publicKeySpki: ByteArray) : DeviceKey {
    override fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(privateKey); update(data); sign() }

    companion object {
        private const val STORE = "AndroidKeyStore"
        const val ALIAS = "signa.device.v1"

        private fun store(): KeyStore = KeyStore.getInstance(STORE).apply { load(null) }

        /** Новый ключ (старый удаляется). */
        fun create(): KeystoreKey {
            delete()
            val g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
            g.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            val kp = g.generateKeyPair()
            return KeystoreKey(kp.private, kp.public.encoded)
        }

        fun load(): KeystoreKey? {
            val ks = store()
            val pk = ks.getKey(ALIAS, null) as? PrivateKey ?: return null
            val cert = ks.getCertificate(ALIAS) ?: return null
            return KeystoreKey(pk, cert.publicKey.encoded)
        }

        fun delete() {
            runCatching { store().deleteEntry(ALIAS) }
        }
    }
}
