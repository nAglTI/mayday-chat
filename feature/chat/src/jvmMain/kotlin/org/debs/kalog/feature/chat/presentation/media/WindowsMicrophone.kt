package org.debs.kalog.feature.chat.presentation.media

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinNT.HANDLE
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary

internal interface WaveInputApi : StdCallLibrary {
    fun waveInGetNumDevs(): Int
    fun waveInMessage(device: Pointer?, message: Int, result: Pointer, size: Pointer?): Int
    fun waveInOpen(device: PointerByReference, index: Int, format: Pointer, event: HANDLE, instance: Pointer?, flags: Int): Int
    fun waveInGetID(device: Pointer, index: IntByReference): Int
    fun waveInPrepareHeader(device: Pointer, header: Pointer, size: Int): Int
    fun waveInAddBuffer(device: Pointer, header: Pointer, size: Int): Int
    fun waveInStart(device: Pointer): Int
    fun waveInReset(device: Pointer): Int
    fun waveInUnprepareHeader(device: Pointer, header: Pointer, size: Int): Int
    fun waveInClose(device: Pointer): Int
}

@Structure.FieldOrder("data", "length", "recorded", "user", "flags", "loops", "next", "reserved")
internal class WaveInputHeader : Structure() {
    @JvmField var data: Pointer? = null
    @JvmField var length = 0
    @JvmField var recorded = 0
    @JvmField var user: Pointer? = null
    @JvmField var flags = 0
    @JvmField var loops = 0
    @JvmField var next: Pointer? = null
    @JvmField var reserved: Pointer? = null
    val pcm = Memory(microphoneBytes.toLong())
    init { data = pcm; length = microphoneBytes; write() }
}

internal class WindowsMicrophone(endpoint: String) : MicrophoneInput {
    private val api = Native.load("winmm", WaveInputApi::class.java)
    private val kernel = Kernel32.INSTANCE
    private val event = checkNotNull(kernel.CreateEvent(null, false, false, null))
    private var handle: Pointer? = null
    private val buffers = mutableListOf<WaveInputHeader>()
    private var next = 0

    init {
        try {
            val index = if (endpoint.isEmpty()) -1 else (0 until api.waveInGetNumDevs()).first { endpointId(it).equals(endpoint, true) }
            val result = PointerByReference()
            Memory(18).use { format ->
                format.clear()
                format.setShort(0, 1)
                format.setShort(2, 1)
                format.setInt(4, microphoneRate)
                format.setInt(8, microphoneRate * 2)
                format.setShort(12, 2)
                format.setShort(14, 16)
                val callbackEvent = 0x50000
                val defaultCommunication = if (index == -1) 0x10 else 0
                check(api.waveInOpen(result, index, format, event, null, callbackEvent or defaultCommunication) == 0)
            }
            val device = checkNotNull(result.value)
            handle = device
            if (endpoint.isNotEmpty()) {
                val opened = IntByReference()
                check(api.waveInGetID(device, opened) == 0 && endpointId(opened.value).equals(endpoint, true))
            }
            repeat(4) {
                val header = WaveInputHeader()
                check(api.waveInPrepareHeader(device, header.pointer, header.size()) == 0)
                buffers += header
                check(api.waveInAddBuffer(device, header.pointer, header.size()) == 0)
            }
            check(api.waveInStart(device) == 0)
        } catch (e: Throwable) { close(); throw e }
    }

    private fun endpointId(index: Int): String? {
        val device = Pointer.createConstant(index.toLong())
        Memory(4).use { size ->
            if (api.waveInMessage(device, 0x812, size, null) != 0) return null
            val bytes = size.getInt(0)
            if (bytes !in 2..65536) return null
            Memory(bytes.toLong()).use { id ->
                if (api.waveInMessage(device, 0x811, id, Pointer.createConstant(bytes.toLong())) != 0) return null
                return id.getWideString(0)
            }
        }
    }

    override fun discardQueued() {
        val device = checkNotNull(handle)
        check(api.waveInReset(device) == 0)
        for (header in buffers) check(api.waveInAddBuffer(device, header.pointer, header.size()) == 0)
        next = 0
        check(api.waveInStart(device) == 0)
    }

    override fun read(frame: ByteArray, offset: Int): Int {
        val device = checkNotNull(handle)
        val header = buffers[next]
        if ((header.readField("flags") as Int) and 1 == 0) {
            kernel.WaitForSingleObject(event, 15)
            return 0
        }
        val count = header.readField("recorded") as Int
        check(offset == 0 && count == frame.size)
        header.pcm.read(0, frame, 0, count)
        check(api.waveInAddBuffer(device, header.pointer, header.size()) == 0)
        next = (next + 1) % buffers.size
        return count
    }

    override fun close() {
        try {
            handle?.let { device ->
                try {
                    api.waveInReset(device)
                    for (header in buffers) {
                        var status = api.waveInUnprepareHeader(device, header.pointer, header.size())
                        val stillPlaying = 33
                        while (status == stillPlaying) {
                            api.waveInReset(device)
                            kernel.WaitForSingleObject(event, 20)
                            status = api.waveInUnprepareHeader(device, header.pointer, header.size())
                        }
                        header.pcm.clear()
                        header.pcm.close()
                    }
                } finally {
                    api.waveInClose(device)
                    handle = null
                }
            }
        } finally { kernel.CloseHandle(event) }
    }
}
