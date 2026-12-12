package com.ggumtak.readeraplus.sync

import org.junit.Assert.*
import org.junit.Test

class ShelfOrderTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val c = "c".repeat(64)

    @Test fun concurrentMovesAreIdempotentAndKeepAbsentBooks() {
        val old = ShelfOrder().front(c, 12)
        val left = old.front(a, 15)
        val right = old.front(b, 25)
        val merged = left.merge(right)
        assertEquals(merged, right.merge(left))
        assertEquals(merged, merged.merge(old).merge(right))
        assertEquals(merged, ShelfOrder.decode(merged.encode()))
        assertEquals(setOf(a, b), merged.keys().take(2).toSet())
        assertEquals(c, merged.keys().last())
        val again = merged.front(c, 12)
        assertEquals(c, again.merge(left).keys().first())
        assertEquals(3, again.keys().size)
    }

    @Test fun everyThreeBookPermutationCanBeReachedWithoutMovingNeighbours() {
        val original = ShelfOrder().front(c, 12).front(b, 11).front(a, 10)
        val sizes = mapOf(a to 10L, b to 11L, c to 12L)
        for (moving in original.keys()) for (index in 0..2) {
            val others = original.keys() - moving
            val updated = original.insert(moving, sizes.getValue(moving), others.take(index).map { it to sizes.getValue(it) })
            val expected = others.toMutableList().apply { add(index, moving) }
            assertEquals(expected, ShelfOrder.decode(updated.encode()).merge(original).keys())
            others.forEach { assertEquals(original.moves[it], updated.moves[it]) }
        }
        val second = original.insert(a, 10, listOf(b to 11L))
        assertEquals(listOf(c, b, a), second.insert(c, 12, emptyList()).keys())
    }

    @Test fun inferredPositionsNeverReplaceExplicitMovesAndConcurrentInsertionsConverge() {
        val start = ShelfOrder().insert(c, 12, listOf(a to 10L, b to 11L))
        assertEquals(listOf(a, b, c), start.keys())
        val offline = ShelfOrder().front(b, 11)
        assertEquals(offline.moves[b], start.merge(offline).moves[b])
        val left = start.insert("d".repeat(64), 13, listOf(a to 10L))
        val right = start.insert("e".repeat(64), 14, listOf(a to 10L))
        val merged = left.merge(right)
        assertEquals(merged.keys(), right.merge(left).keys())
        assertEquals(5, merged.keys().size)
        assertEquals(a, merged.keys().first())
        assertEquals(listOf(b, c), merged.keys().takeLast(2))
    }

    @Test fun rejectUnknownOrIncompleteOrderInsteadOfReplacingIt() {
        for (value in listOf("""{"v":2,"moves":[]}""", """{"v":1}""", """{"v":1,"moves":[{}]}""")) {
            assertThrows(Exception::class.java) { ShelfOrder.decode(value) }
        }
    }
}
