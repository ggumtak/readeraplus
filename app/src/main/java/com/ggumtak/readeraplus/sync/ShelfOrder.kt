package com.ggumtak.readeraplus.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** A move to the front supersedes only this book's earlier moves. Logical time avoids clock skew.
 * Two offline moves at the same counter are ordered by immutable event id, never by arrival order. */
internal data class Move(val hash: String, val size: Long, val clock: Long, val event: String) {
    init {
        require(hash.matches(Regex("[0-9a-f]{64}")) && size > 0 && clock in 1 until Long.MAX_VALUE)
        require(UUID.fromString(event).toString() == event)
    }
}

internal data class ShelfOrder(val moves: Map<String, Move> = emptyMap()) {
    private val byTime = compareBy<Move>({ it.clock }, { it.event }, { it.hash })

    fun keys() = moves.values.sortedWith(byTime.reversed()).map { it.hash }

    fun front(hash: String, size: Long): ShelfOrder {
        val next = (moves.values.maxOfOrNull { it.clock } ?: 0L) + 1
        return ShelfOrder(moves + (hash to Move(hash, size, next, UUID.randomUUID().toString())))
    }

    fun merge(other: ShelfOrder): ShelfOrder {
        val result = moves.toMutableMap()
        for ((key, move) in other.moves) {
            result[key] = maxOf(result[key] ?: move, move, byTime)
        }
        return ShelfOrder(result)
    }

    fun encode(): String {
        val array = JSONArray()
        for (m in moves.values) array.put(JSONObject().put("hash", m.hash).put("size", m.size)
            .put("clock", m.clock).put("event", m.event))
        return JSONObject().put("v", 1).put("moves", array).toString()
    }

    companion object {
        fun decode(text: String): ShelfOrder {
            val obj = JSONObject(text)
            require(obj.getInt("v") == 1)
            val array = obj.getJSONArray("moves")
            val moves = mutableMapOf<String, Move>()
            for (i in 0 until array.length()) {
                val m = array.getJSONObject(i)
                val move = Move(m.getString("hash"), m.getLong("size"), m.getLong("clock"), m.getString("event"))
                require(moves.put(move.hash, move) == null)
            }
            return ShelfOrder(moves)
        }
    }
}

/** Never trust a filename, row id or an unchanged mtime as proof of identity. */
internal fun File.bookHash(active: () -> Boolean = { true }): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val size = length()
    val stamp = lastModified()
    inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            check(active())
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    check(length() == size && lastModified() == stamp)
    return digest.digest().hex()
}
