package org.debs.kalog.feature.chat.data.profile

import org.debs.kalog.core.crypto.AppleProfileSigning

internal actual object ProfileSigning {
    actual suspend fun publicKey(seed: ByteArray) = AppleProfileSigning.publicKey(seed)
    actual suspend fun sign(seed: ByteArray, message: ByteArray) = AppleProfileSigning.sign(seed, message)
    actual suspend fun verify(key: ByteArray, message: ByteArray, signature: ByteArray) =
        key.size == 32 && signature.size == 64 && AppleProfileSigning.verify(key, message, signature)
}
