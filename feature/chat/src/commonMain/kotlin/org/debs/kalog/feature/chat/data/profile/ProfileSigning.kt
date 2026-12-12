package org.debs.kalog.feature.chat.data.profile

internal expect object ProfileSigning {
    suspend fun publicKey(seed: ByteArray): ByteArray
    suspend fun sign(seed: ByteArray, message: ByteArray): ByteArray
    suspend fun verify(key: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}
