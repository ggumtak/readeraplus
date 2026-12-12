package com.ggumtak.readeraplus.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.security.MessageDigest
import java.util.UUID

/** A move to the front supersedes only this book's earlier moves. Logical time avoids clock skew.
 * Two offline moves at the same counter are ordered by immutable event id, never by arrival order. */
internal data class Move(
    val hash: String, val size: Long, val clock: Long, val event: String,
    val rank: String? = null, val seed: Boolean = false,
) {
    init {
        require(hash.matches(Regex("[0-9a-f]{64}")) && size > 0 && clock in 1 until Long.MAX_VALUE)
        require(UUID.fromString(event).toString() == event)
        require(rank == null || (rank.length <= 4096 && rank.matches(Regex("-?[0-9]+(\\.[0-9]+)?"))))
        require(!seed || rank != null)
    }

    // Old front-only records already sort by (clock, event). Map them injectively
    // into the same numeric space without rewriting any remote record.
    val position: BigDecimal by lazy {
        rank?.toBigDecimal() ?: clock.toBigDecimal() + fraction(event)
    }
}

private fun fraction(id: String) = BigDecimal(BigInteger(id.replace("-", ""), 16), 39)

internal data class ShelfOrder(val moves: Map<String, Move> = emptyMap()) {

    private val ordered by lazy {
        moves.values.sortedWith(compareByDescending<Move> { it.position }.then(byTime.reversed())).map { it.hash }
    }
    fun keys() = ordered

    fun front(hash: String, size: Long): ShelfOrder {
        val next = (moves.values.maxOfOrNull { it.clock } ?: 0L) + 1
        return ShelfOrder(moves + (hash to Move(hash, size, next, UUID.randomUUID().toString())))
    }

    /** Prefix is the visible order before the insertion point, excluding the moving book.
     * Only previously unranked prefix books need initial positions. Absent records survive.
     * A new fractional position between neighbours avoids rewriting the rest of the shelf. */
    fun insert(hash: String, size: Long, prefix: List<Pair<String, Long>>): ShelfOrder {
        if (prefix.isEmpty()) return front(hash, size)
        val records = moves.toMutableMap()
        records.remove(hash)
        val clock = (moves.values.maxOfOrNull { it.clock } ?: 0L) + 1
        var tail = records.values.minOfOrNull { it.position } ?: BigDecimal.ZERO
        for ((key, bytes) in prefix) {
            require(key != hash)
            if (key in records) continue
            val event = UUID.randomUUID().toString()
            tail = tail - BigDecimal.ONE + fraction(event)
            records[key] = Move(key, bytes, clock, event, tail.toPlainString(), seed = true)
        }
        val above = records.getValue(prefix.last().first).position
        val below = records.values.map { it.position }.filter { it < above }.maxOrNull() ?: above - BigDecimal.ONE
        val event = UUID.randomUUID().toString()
        // Reserve a small decimal interval around the midpoint for the event id.
        // Rounding the midpoint avoids accumulating 39 decimal places on every edit.
        val gap = above - below
        val scale = gap.scale() - gap.precision() + 2
        val middle = (below + gap.multiply(BigDecimal("0.5"))).setScale(scale, RoundingMode.DOWN)
        val rank = middle + fraction(event).scaleByPowerOfTen(-scale)
        records[hash] = Move(hash, size, clock, event, rank.stripTrailingZeros().toPlainString())
        return ShelfOrder(records)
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
            .put("clock", m.clock).put("event", m.event).apply {
                m.rank?.let { put("rank", it) }
                if (m.seed) put("seed", true)
            })
        return JSONObject().put("v", 1).put("moves", array).toString()
    }

    companion object {
        // Inferred prefix positions must never replace explicit offline moves.
        val byTime = compareBy<Move>({ !it.seed }, { it.clock }, { it.event }, { it.hash })

        fun decode(text: String): ShelfOrder {
            val obj = JSONObject(text)
            require(obj.getInt("v") == 1)
            val array = obj.getJSONArray("moves")
            val moves = mutableMapOf<String, Move>()
            for (i in 0 until array.length()) {
                val m = array.getJSONObject(i)
                val move = Move(m.getString("hash"), m.getLong("size"), m.getLong("clock"), m.getString("event"),
                    if (m.has("rank")) m.getString("rank") else null, m.optBoolean("seed"))
                require(moves.put(move.hash, move) == null)
            }
            return ShelfOrder(moves)
        }
    }
}

/** Never trust a filename, row id or an unchanged mtime as proof of identity. */
internal fun File.bookHash(
    active: () -> Boolean = { true }, buffer: ByteArray = ByteArray(65536), priority: PdfPageWork.Yield? = null,
    onBlock: ((Int) -> Unit)? = null,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val size = length()
    val stamp = lastModified()
    inputStream().use { input ->
        while (true) {
            check(active())
            var n = input.read(buffer)
            if (n < 0) break
            // Only a manual export needs deterministic block boundaries across two passes.
            if (onBlock != null) {
                while (n < buffer.size) {
                    check(active())
                    val count = input.read(buffer, n, buffer.size - n)
                    if (count < 0) break
                    check(count > 0)
                    n += count
                }
            }
            digest.update(buffer, 0, n)
            onBlock?.invoke(n)
            priority?.betweenBlocks()
        }
    }
    check(length() == size && lastModified() == stamp)
    return digest.digest().hex()
}
