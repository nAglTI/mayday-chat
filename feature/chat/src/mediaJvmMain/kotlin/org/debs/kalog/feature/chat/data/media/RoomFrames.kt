package org.debs.kalog.feature.chat.data.media

import kotlinx.coroutines.Job
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class MediaSource(val session: String, val slot: Int, val screen: String? = null)

internal class FrameRoute(
    private val frames: RoomFrames,
    private val permission: Job? = null,
    private val wantsScreen: (String) -> Boolean = { false },
) {
    val direct: Boolean get() = permission != null
    @Volatile var generation = -1L
    @Volatile var live = true
        get() = field && permission?.isActive != false
    @Volatile var send = emptySet<Int>()
    @Volatile var receive = emptyMap<String, MediaSource>()
    @Volatile var screen: String? = null

    fun canSend(slot: Int) = slot in send && (slot != 2 || screen?.let(wantsScreen) == true)
    fun transform(slot: Int?, mid: String?, bytes: ByteArray): ByteArray? = frames.transform(this, slot, mid, bytes)
}

internal class RoomFrames {
    private class Stream(val key: ByteArray, val salt: ByteArray) {
        var next = 0L
        var highest = -1L
        val received = LongArray(128) { -1 }
        fun erase() { key.fill(0); salt.fill(0) }
    }

    private var generation = -1L
    private var floor = 0L
    private var revision = -1L
    private var base = byteArrayOf()
    private var self = ""
    private var bits = 0
    private var leaves = emptyMap<String, Int>()
    private val streams = mutableMapOf<Long, Stream>()
    private var until = 0L
    private var wallUntil = 0L
    private var closed = false
    @Volatile var watches = emptyMap<String, String>()
    @Volatile var accepted = 0L
        private set
    @Volatile var rejected = 0L
        private set

    @Synchronized fun invalidate(nextGeneration: Long, minimum: Long) {
        if (nextGeneration < generation) return
        generation = nextGeneration
        floor = maxOf(floor, minimum)
        until = 0
        if (revision < floor) erase()
    }

    @Synchronized fun install(expectedGeneration: Long, epoch: Long, owner: String, senderBits: Int,
                              roster: Map<String, Int>, secret: ByteArray) {
        try {
            check(!closed && generation <= expectedGeneration && epoch >= floor && epoch >= revision)
            if (epoch == revision) return
            require(senderBits in 0..31 && owner in roster && roster.values.all { it >= 0 && it.toLong() < (1L shl senderBits) })
            erase()
            generation = expectedGeneration
            floor = epoch
            revision = epoch
            base = secret.copyOf()
            bits = senderBits
            leaves = roster.toMap()
            self = owner
        } finally { secret.fill(0) }
    }

    @Synchronized fun renew(expectedGeneration: Long, epoch: Long, started: Long, wallStarted: Long): Boolean {
        if (closed || epoch != revision || expectedGeneration != generation) return false
        until = minOf(started + 60_000_000_000L, System.nanoTime() + 30_000_000_000L)
        wallUntil = minOf(wallStarted + 60_000, System.currentTimeMillis() + 30_000)
        return active()
    }

    @Synchronized fun pause() { until = 0 }
    @Synchronized fun active(expectedGeneration: Long) = generation == expectedGeneration && active()
    @Synchronized fun active() = !closed && base.isNotEmpty() && System.nanoTime() < until && System.currentTimeMillis() < wallUntil

    private fun erase() {
        base.fill(0)
        base = byteArrayOf()
        streams.values.forEach { it.erase() }
        streams.clear()
        leaves = emptyMap()
        accepted = 0
        rejected = 0
    }

    @Synchronized fun close() { closed = true; until = 0; watches = emptyMap(); erase() }

    private fun derive(label: String, kid: Long, size: Int): ByteArray {
        val info = label.toByteArray(Charsets.US_ASCII) + ByteBuffer.allocate(10).putLong(kid).putShort(4).array()
        return ByteArray(size).also {
            HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(base, null, info)); generateBytes(it, 0, size) }
        }
    }

    private fun length(value: Long) = if (value < 8) 0 else (64 - java.lang.Long.numberOfLeadingZeros(value) + 7) / 8
    private fun field(value: Long, size: Int) = if (size == 0) value.toInt() else 7 + size
    private fun header(kid: Long, counter: Long): ByteArray {
        val k = length(kid)
        val c = length(counter)
        val buf = ByteBuffer.allocate(1 + k + c)
        buf.put(((field(kid,k) shl 4) or field(counter,c)).toByte())
        for (i in k - 1 downTo 0) buf.put((kid ushr (8 * i)).toByte())
        for (i in c - 1 downTo 0) buf.put((counter ushr (8 * i)).toByte())
        return buf.array()
    }

    private fun read(buf: ByteBuffer, code: Int): Long {
        if (code < 8) return code.toLong()
        val size = code - 7
        require(size <= 7 && buf.remaining() >= size && buf.get(buf.position()).toInt() != 0)
        var value = 0L
        repeat(size) { value = (value shl 8) or (buf.get().toLong() and 255) }
        require(value >= 8)
        return value
    }

    @Synchronized fun transform(route: FrameRoute, slot: Int?, mid: String?, frame: ByteArray): ByteArray? {
        if (!route.live || route.generation != generation || !active() || frame.isEmpty()) return null
        val sending = slot != null
        val source = if (slot != null && route.canSend(slot)) MediaSource(self, slot) else if (!sending) route.receive[mid] else null
        if (source == null || source.slot !in 0..2 || (!sending && source.session == self)) return null
        if (!sending && source.slot == 2 && (source.screen == null || watches[source.session] != source.screen)) return null
        val leaf = leaves[source.session] ?: return null
        val kid = ((((source.slot.toLong() shl bits) or leaf.toLong()) shl 8) or (revision and 255))
        val stream = streams.getOrPut(kid) { Stream(derive("SFrame 1.0 Secret key ",kid,16), derive("SFrame 1.0 Secret salt ",kid,12)) }
        val prefix = if (source.slot == 0) 1 else if (frame[0].toInt() and 1 != 0) 3 else 10
        if (frame.size <= prefix) return null
        try {
            val ctr: Long
            val h: ByteArray
            if (sending) {
                if (stream.next >= (1L shl 32)) return null
                ctr = stream.next++
                h = header(kid,ctr)
            } else {
                val buf = ByteBuffer.wrap(frame).apply { position(prefix) }
                val code = buf.get().toInt() and 255
                if (read(buf,code ushr 4) != kid) { rejected++; return null }
                ctr = read(buf,code and 15)
                if (ctr >= (1L shl 32) || ctr <= stream.highest - 128 || stream.received[(ctr and 127).toInt()] == ctr) return null
                if (buf.remaining() <= 16) { rejected++; return null }
                h = frame.copyOfRange(prefix,buf.position())
            }
            val nonce = stream.salt.copyOf()
            for (i in 0..7) nonce[11-i] = (nonce[11-i].toInt() xor (ctr ushr (8*i)).toInt()).toByte()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(if (sending) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(stream.key,"AES"), GCMParameterSpec(128,nonce))
            cipher.updateAAD(h)
            cipher.updateAAD(frame,0,prefix)
            val offset = prefix + if (sending) 0 else h.size
            val length = frame.size - offset
            val outPrefix = prefix + if (sending) h.size else 0
            val out = ByteArray(outPrefix + cipher.getOutputSize(length))
            frame.copyInto(out,0,0,prefix)
            if (sending) h.copyInto(out,prefix)
            val written = cipher.doFinal(frame,offset,length,out,outPrefix)
            if (!route.live || route.generation != generation || !active() || (!sending && (route.receive[mid] != source ||
                    (source.slot == 2 && watches[source.session] != source.screen))) || (slot != null && !route.canSend(slot))) {
                out.fill(0)
                return null
            }
            if (!sending) {
                stream.highest = maxOf(stream.highest,ctr)
                stream.received[(ctr and 127).toInt()] = ctr
                accepted++
            }
            return if (written + outPrefix == out.size) out else out.copyOf(written + outPrefix).also { out.fill(0) }
        } catch (_: GeneralSecurityException) { rejected++; return null }
        catch (_: IllegalArgumentException) { rejected++; return null }
    }
}
