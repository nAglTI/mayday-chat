package org.debs.kalog.core.crypto

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlin.io.encoding.Base64

object SessionCrypto {
    private val urlEncoding = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun nonce(size: Int = 16): String = urlEncoding.encode(CryptographyRandom.nextBytes(size))

    suspend fun sha256(bytes: ByteArray): ByteArray =
        CryptographyProvider.Default.get(SHA256).hasher().hash(bytes)

    suspend fun requestSigner(secret: String): suspend (ByteArray) -> String {
        val raw = urlEncoding.decode(secret)
        val key = try {
            require(raw.size == 32)
            CryptographyProvider.Default.get(HMAC).keyDecoder(SHA256).decodeFromByteArray(HMAC.Key.Format.RAW, raw)
        } finally {
            raw.fill(0)
        }
        return { message -> urlEncoding.encode(key.signatureGenerator().generateSignature(message)) }
    }
}
