package org.debs.kalog.core.crypto

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EdDSA

object AppleProfileSigning {
    private val algorithm get() = CryptographyProvider.Default.get(EdDSA)
    private suspend fun privateKey(seed: ByteArray) = algorithm.privateKeyDecoder(EdDSA.Curve.Ed25519)
        .decodeFromByteArray(EdDSA.PrivateKey.Format.RAW, seed)

    suspend fun publicKey(seed: ByteArray): ByteArray =
        privateKey(seed).getPublicKey().encodeToByteArray(EdDSA.PublicKey.Format.RAW)

    suspend fun sign(seed: ByteArray, message: ByteArray): ByteArray =
        privateKey(seed).signatureGenerator().generateSignature(message)

    suspend fun verify(key: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        algorithm.publicKeyDecoder(EdDSA.Curve.Ed25519).decodeFromByteArray(EdDSA.PublicKey.Format.RAW, key)
            .signatureVerifier().tryVerifySignature(message, signature)
}
