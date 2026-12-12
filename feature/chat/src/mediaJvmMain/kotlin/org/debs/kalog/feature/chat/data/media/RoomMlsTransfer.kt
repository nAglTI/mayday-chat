package org.debs.kalog.feature.chat.data.media

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val PART_LENGTH = 24 * 1024
private const val MAX_RECORD_LENGTH = ((65536 + 2) / 3) * 4
private const val MAX_PARTS = 65 * ((MAX_RECORD_LENGTH + PART_LENGTH - 1) / PART_LENGTH)

internal class OutgoingMlsSync(private val welcome: String?, private val commits: List<String>) {
    private val records = listOfNotNull(welcome) + commits
    private val partsPerRecord = records.map { (it.length + PART_LENGTH - 1) / PART_LENGTH }
    private val total = partsPerRecord.sum()
    private val split = records.sumOf { it.length } > PART_LENGTH
    var part = 0
        private set

    init {
        require(commits.size <= 64 && records.all { it.length in 1..MAX_RECORD_LENGTH })
    }

    fun advance(requested: Int): Boolean {
        if (!split || requested != part + 1 || requested >= total) return false
        part = requested
        return true
    }

    fun message(): Pair<String, JsonObject> {
        if (!split) return "sync" to buildJsonObject {
            welcome?.let { put("welcome", it) }
            put("commits", JsonArray(commits.map(::JsonPrimitive)))
        }

        var index = part
        for ((record, body) in records.withIndex()) {
            val count = partsPerRecord[record]
            if (index >= count) {
                index -= count
                continue
            }
            val start = index * PART_LENGTH
            val end = minOf(start + PART_LENGTH, body.length)
            return "sync-part" to buildJsonObject {
                put("part", part)
                put("total", total)
                put("welcome", welcome != null && record == 0)
                put("last", end == body.length)
                put("data", body.substring(start, end))
            }
        }
        error("Missing MLS record")
    }
}

internal class IncomingMlsSync {
    var nextPart = 0
        private set
    private var total = 0
    private var welcome = false
    private val record = StringBuilder()

    fun append(data: JsonObject, apply: (Boolean, String) -> Unit): Boolean {
        if (data.number("part") != nextPart.toLong()) return false
        val count = data.number("total")
        require(count in 2L..MAX_PARTS.toLong() && (nextPart == 0 || count == total.toLong()))
        total = count.toInt()
        check(nextPart < total)
        val isWelcome = data.flag("welcome")
        if (record.isEmpty()) {
            require(!isWelcome || nextPart == 0)
            welcome = isWelcome
        } else require(isWelcome == welcome)

        val content = data.string("data")
        val last = data.flag("last")
        require(content.length in 1..PART_LENGTH && record.length + content.length <= MAX_RECORD_LENGTH)
        require(last || (content.length == PART_LENGTH && nextPart + 1 < total))
        record.append(content)
        if (last) {
            apply(welcome, record.toString())
            record.setLength(0)
        }
        nextPart++
        return nextPart == total
    }
}
