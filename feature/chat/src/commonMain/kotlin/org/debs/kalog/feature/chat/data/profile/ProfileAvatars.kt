package org.debs.kalog.feature.chat.data.profile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.crypto.SessionCrypto
import org.debs.kalog.feature.chat.data.cache.ChatAttachmentFileCache
import org.debs.kalog.feature.chat.data.remote.api.ChatApiService
import org.debs.kalog.feature.chat.domain.model.ChatAttachment
import org.debs.kalog.feature.chat.domain.model.ChatAttachmentKind
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

internal class AvatarFiles(
    private val cache: ChatAttachmentFileCache,
    private val api: ChatApiService,
    private val cipher: EncryptionService,
) {
    private val locks = List(8) { Mutex() }
    private val memory = LinkedHashMap<AvatarRef, ByteArray>()
    private val memoryLock = Mutex()

    suspend fun selected(file: ChatAttachment): ByteArray = withContext(Dispatchers.Default) {
        require(file.sizeBytes == null || file.sizeBytes in 1..MAX_AVATAR_BYTES.toLong())
        val bytes = file.contentBytes ?: cache.readBytes(checkNotNull(file.localUri), 0, MAX_AVATAR_BYTES + 1)
        AvatarImages.prepare(checkNotNull(bytes))
    }

    suspend fun remember(ref: AvatarRef, encrypted: ByteArray, plain: ByteArray) {
        cache.putEncrypted(ref.id, null, null, encrypted, plain.size.toLong(), ref.key)
        memoryLock.withLock {
            memory[ref] = plain
            var size = memory.values.sumOf { it.size }
            while (size > 8 * 1024 * 1024) size -= memory.remove(memory.keys.first())!!.size
        }
    }

    suspend fun load(ref: AvatarRef): ByteArray = withContext(Dispatchers.Default) {
        require(ref.valid())
        locks[(ref.id.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            memoryLock.withLock { memory[ref] }?.let { return@withContext it }
            val model = ChatAttachment(ref.id, ChatAttachmentKind.Image, "", decryptionKey = ref.key)
            val cached = cache.get(model)
            if (cached != null && cached.sizeBytes in 1..MAX_AVATAR_BYTES.toLong()) {
                cache.readBytes(cached.localUri, 0, MAX_AVATAR_BYTES + 1)?.let {
                    AvatarImages.validate(it)
                    return@withContext it
                }
            }
            val encrypted = api.downloadAvatar(ref.id, MAX_AVATAR_BYTES + 28)
            val plain = cipher.decryptAttachment(encrypted, ref.key)
            AvatarImages.validate(plain)
            remember(ref, encrypted, plain)
            plain
        }
    }

    suspend fun reset() = memoryLock.withLock { memory.clear() }
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal class AvatarManager(
    private val store: ProfileStore,
    private val files: AvatarFiles,
    private val api: ChatApiService,
    private val cipher: EncryptionService,
    private val exchange: ProfileExchange,
) {
    private val lock = Mutex()
    private val recovery = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun resumePending() {
        recovery.launch {
            try { recover() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }

    suspend fun reset() {
        recovery.coroutineContext.cancelChildren()
        lock.withLock { }
    }

    private suspend fun tag(id: String?) = if (id == null) "" else
        SessionCrypto.sha256(id.encodeToByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    suspend fun replace(selection: ChatAttachment?) = lock.withLock {
        settle()
        val plain = selection?.let { files.selected(it) }
        val own = store.own()
        if (plain == null && own.profile.avatar == null) return@withLock
        val slot = own.slot ?: AvatarSlot(Uuid.random().toString(), cipher.generateAttachmentKey().key).also { newSlot ->
            store.changeOwn { it.copy(slot = newSlot, settingsVersion = nextProfileVersion(it.settingsVersion)) }
        }
        if (!slot.registered) {
            val seed = Base64.decode(slot.seed)
            try { api.registerAttachmentSlot(slot.id, Base64.encode(ProfileSigning.publicKey(seed))) }
            finally { seed.fill(0) }
            store.changeOwn { it.copy(slot = slot.copy(registered = true)) }
        }
        val next = plain?.let {
            val upload = api.initAttachmentUpload(0, slot.id)
            val ref = AvatarRef(upload.attachmentId, cipher.generateAttachmentKey().key)
            require(ref.valid())
            val encrypted = cipher.encryptAttachment(it, ref.key)
            api.uploadAttachment(ref.id, upload.uploadToken, encrypted, "application/octet-stream")
            files.remember(ref, encrypted, it)
            ref
        }
        val before = tag(own.profile.avatar?.id)
        store.changeOwn { it.copy(pendingAvatar = PendingAvatar(before, next)) }
        settle()
    }

    suspend fun recover() = lock.withLock { settle() }

    private suspend fun settle() {
        val own = store.own()
        val pending = own.pendingAvatar ?: return
        val slot = checkNotNull(own.slot)
        val challenge = api.slotChallenge(slot.id)
        val after = tag(pending.next?.id)
        if (challenge.current != after) {
            if (challenge.current != pending.before) {
                store.changeOwn { it.copy(pendingAvatar = null) }
                error("Avatar changed on another device")
            }
            val action = if (pending.next == null) "clear" else "publish"
            val message = listOf("mayday/attachment/v1", slot.id, action, challenge.current,
                pending.next?.id.orEmpty(), challenge.nonce).joinToString("\n").encodeToByteArray()
            val seed = Base64.decode(slot.seed)
            val signature = try { Base64.encode(ProfileSigning.sign(seed, message)) } finally { seed.fill(0) }
            try {
                api.manageSlot(slot.id, action, challenge, pending.next?.id, signature)
            } catch (expired: org.debs.kalog.feature.chat.data.remote.api.AvatarUploadExpired) {
                store.changeOwn { it.copy(pendingAvatar = null) }
                throw expired
            }
        }
        store.changeOwn {
            it.copy(pendingAvatar = null, profile = it.profile.copy(version = nextProfileVersion(it.profile.version), avatar = pending.next),
                settingsVersion = nextProfileVersion(it.settingsVersion))
        }
        exchange.flush()
    }
}
