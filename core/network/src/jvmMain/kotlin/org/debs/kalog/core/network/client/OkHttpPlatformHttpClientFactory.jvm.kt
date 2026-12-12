package org.debs.kalog.core.network.client

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import okhttp3.Dispatcher
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.debs.kalog.core.network.config.NetworkEnvironment

class OkHttpPlatformHttpClientFactory(
    private val networkEnvironment: NetworkEnvironment = NetworkEnvironment.Default,
) : PlatformHttpClientFactory {
    override fun create(config: HttpClientConfig<*>.() -> Unit): HttpClient {
        return HttpClient(OkHttp) {
            engine {
                config {
                    dispatcher(
                        Dispatcher().apply {
                            maxRequests = MAX_PARALLEL_REQUESTS
                            maxRequestsPerHost = MAX_PARALLEL_REQUESTS_PER_HOST
                        },
                    )
                    connectTimeout(networkEnvironment.connectTimeoutMillis, TimeUnit.MILLISECONDS)
                    readTimeout(LONG_TRANSFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    writeTimeout(LONG_TRANSFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    callTimeout(0L, TimeUnit.MILLISECONDS)
                    if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
                        networkEnvironment.baseUrl.isNotBlank()
                    ) {
                        val target = Url(networkEnvironment.baseUrl)
                        if (target.protocol == URLProtocol.HTTPS && target.host.equals("localhost", ignoreCase = true)) {
                            val roots = localServerTrustStore()
                            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                            factory.init(roots)
                            val manager = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
                            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
                            sslSocketFactory(tls.socketFactory, manager)
                        }
                    }
                }
            }
            config(this)
        }
    }

    private fun localServerTrustStore(): KeyStore {
        val root = System.getenv("LOCALAPPDATA")?.let { File(it, "Mayday/LocalServer/root.crt") }
        if (root == null || !root.isFile) return KeyStore.getInstance("Windows-ROOT").apply { load(null, null) }

        val certificate = root.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        return KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("Mayday local", certificate)
        }
    }

    private companion object {
        private const val LONG_TRANSFER_TIMEOUT_MS = 60 * 60 * 1000L
        private const val MAX_PARALLEL_REQUESTS = 64
        private const val MAX_PARALLEL_REQUESTS_PER_HOST = 16
    }
}
