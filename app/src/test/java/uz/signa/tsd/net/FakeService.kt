package uz.signa.tsd.net

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.Closeable
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Поддельная служба для JVM-тестов: HTTPS на самоподписанном сертификате (src/test/resources/test-tls.p12, тот же
 * отпечаток — FP), проверка подписи каждого запроса так же, как у службы. Ответ задаёт тест (handler).
 */
class FakeService(private val spki: ByteArray?, private val handler: (Req) -> Pair<Int, String>) : Closeable {
    data class Req(val method: String, val pathAndQuery: String, val seq: Long?, val body: String, val signatureOk: Boolean)

    val requests = CopyOnWriteArrayList<Req>()
    private val server: HttpsServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val host: String get() = "127.0.0.1:${server.address.port}"

    init {
        val ks = KeyStore.getInstance("PKCS12")
        FakeService::class.java.getResourceAsStream("/test-tls.p12")!!.use { ks.load(it, PASS) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, PASS) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        server.httpsConfigurator = HttpsConfigurator(ctx)
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        val body = ex.requestBody.readBytes()
        val pq = ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")
        val seq = ex.requestHeaders.getFirst(Signer.SEQ)?.toLongOrNull()
        val sig = ex.requestHeaders.getFirst(Signer.SIG)
        val ok = spki != null && seq != null && sig != null && runCatching {
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(pub); update(Signer.canonical(ex.requestMethod, pq, seq, body).toByteArray()); verify(Base64.getDecoder().decode(sig))
            }
        }.getOrDefault(false)
        val req = Req(ex.requestMethod, pq, seq, body.toString(Charsets.UTF_8), ok)
        requests += req
        val (code, text) = try { handler(req) } catch (e: DropConnection) { ex.close(); return }
        val bytes = text.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    override fun close() = server.stop(0)

    /** Обрыв соединения без ответа (как пропавший Wi-Fi). */
    class DropConnection : RuntimeException()

    companion object {
        private val PASS = "test".toCharArray()
        const val FP = "4e02fd62998a6c3a739decfedcc4f511fd5e4f9bf361243a5817fe5af43b7668"
    }
}
