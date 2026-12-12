package org.debs.kalog.feature.chat.data.profile

import org.debs.kalog.feature.chat.presentation.platform.loadImagePreview

internal const val MAX_AVATAR_BYTES = 4 * 1024 * 1024

internal object AvatarImages {
    private fun ByteArray.u(i: Int) = this[i].toInt() and 255
    private fun ByteArray.le(i: Int) = u(i) + (u(i + 1) shl 8)
    private fun ByteArray.be(i: Int) = (u(i) shl 8) + u(i + 1)
    private fun ByteArray.be32(i: Int) = (be(i).toLong() shl 16) + be(i + 2)
    private fun gif(data: ByteArray) = data.size >= 13 && data.decodeToString(0, 6) in setOf("GIF87a", "GIF89a")

    fun prepare(data: ByteArray): ByteArray {
        require(data.size in 13..MAX_AVATAR_BYTES)
        if (gif(data)) return cleanGif(data)
        dimensions(data, 8192, 20_000_000L)
        val resized = checkNotNull(loadImagePreview(null, data, 512))
        validate(resized)
        return resized
    }

    fun validate(data: ByteArray) {
        require(data.size in 13..MAX_AVATAR_BYTES)
        if (gif(data)) cleanGif(data) else dimensions(data, 1024, 1024L * 1024)
    }

    private fun dimensions(data: ByteArray, maxSide: Int, maxPixels: Long) {
        fun accept(w: Long, h: Long) {
            require(w in 1..maxSide.toLong() && h in 1..maxSide.toLong() && w * h <= maxPixels)
        }
        if (data.size >= 24 && data.u(0) == 137 && data.decodeToString(1, 4) == "PNG" &&
            data.decodeToString(12, 16) == "IHDR") {
            accept(data.be32(16), data.be32(20))
            return
        }
        require(data.be(0) == 0xffd8)
        var i = 2
        while (i + 4 < data.size) {
            require(data.u(i++) == 255)
            while (i < data.size && data.u(i) == 255) i++
            val marker = data.u(i++)
            val length = data.be(i)
            require(length >= 2 && i + length <= data.size)
            if (marker in setOf(0xc0, 0xc1, 0xc2)) {
                require(length >= 8)
                accept(data.be(i + 5).toLong(), data.be(i + 3).toLong())
                return
            }
            require(marker != 0xda)
            i += length
        }
        error("Unsupported avatar image")
    }

    private fun cleanGif(data: ByteArray): ByteArray {
        val width = data.le(6)
        val height = data.le(8)
        require(width in 1..1024 && height in 1..1024)
        fun table(flags: Int) = if (flags and 128 == 0) 0 else 3 * (2 shl (flags and 7))
        val output = ByteArray(data.size)
        var written = 0
        fun keep(start: Int, end: Int) {
            data.copyInto(output, written, start, end)
            written += end - start
        }
        var i = 13 + table(data.u(10))
        keep(0, i)
        fun blocks() {
            do {
                val n = data.u(i++)
                i += n
                require(i <= data.size)
            } while (n > 0)
        }
        var frames = 0
        while (i < data.size) {
            val start = i
            when (data.u(i++)) {
                0x2c -> {
                    require(i + 9 < data.size)
                    val w = data.le(i + 4)
                    val h = data.le(i + 6)
                    require(w > 0 && h > 0 && data.le(i) + w <= width && data.le(i + 2) + h <= height)
                    i += 9 + table(data.u(i + 8))
                    require(data.u(i++) in 2..8)
                    blocks()
                    frames++
                    require(frames <= 120 && width.toLong() * height * frames <= 16_000_000L)
                    keep(start, i)
                }
                0x21 -> {
                    val type = data.u(i++)
                    blocks()
                    if (type == 0xf9 && i - start == 8) keep(start, i)
                    if (type == 0xff && i - start == 19 && data.decodeToString(start + 3, start + 14) == "NETSCAPE2.0") {
                        keep(start, i)
                    }
                }
                0x3b -> {
                    require(frames > 0)
                    keep(start, i)
                    return output.copyOf(written)
                }
                else -> error("Invalid GIF")
            }
        }
        error("Incomplete GIF")
    }
}
