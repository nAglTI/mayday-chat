package org.debs.kalog.feature.chat.data.profile

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.data.remote.RemoteMessage

internal class ProfileInbox(private val vault: SecureKeyValueStorage, private val json: Json) {
    private val lock = Mutex()

    private suspend fun ids(key: String) = vault.getStringOrNull(key)?.let { json.decodeFromString<List<String>>(it) }.orEmpty()

    suspend fun add(account: String, messages: List<RemoteMessage>) = lock.withLock {
        val records = messages.filter {
            it.toUserId == account && it.id.length == 36 && it.chunks.size == 3 && it.chunks[0] == "opaque_v1" &&
                it.chunks[1].length <= 1024 && it.chunks[2].length <= 65000
        }
        if (records.isEmpty()) return@withLock
        val key = "profile.inbox.$account"
        val index = ids(key).toMutableSet()
        val seen = ids("$key.seen").toHashSet()
        var changed = false
        for (record in records) if (record.id !in seen && index.add(record.id)) {
            vault.putString("$key.${record.id}", json.encodeToString(record))
            changed = true
        }
        if (changed) vault.putString(key, json.encodeToString(index.toList()))
    }

    suspend fun pending(account: String): List<RemoteMessage> = lock.withLock {
        val key = "profile.inbox.$account"
        ids(key).mapNotNull { id ->
            vault.getStringOrNull("$key.$id")?.let { json.decodeFromString<RemoteMessage>(it) }
        }
    }

    suspend fun acknowledge(account: String, done: Set<String>) = lock.withLock {
        if (done.isEmpty()) return@withLock
        val key = "profile.inbox.$account"
        val remaining = ids(key).filterNot(done::contains)
        val seen = (ids("$key.seen") + done).distinct().takeLast(512)
        vault.putString("$key.seen", json.encodeToString(seen))
        vault.putString(key, json.encodeToString(remaining))
        done.forEach { vault.remove("$key.$it") }
    }
}
