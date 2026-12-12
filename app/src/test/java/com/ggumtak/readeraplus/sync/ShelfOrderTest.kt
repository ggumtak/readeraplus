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

    @Test fun rejectUnknownOrIncompleteOrderInsteadOfReplacingIt() {
        for (value in listOf("""{"v":2,"moves":[]}""", """{"v":1}""", """{"v":1,"moves":[{}]}""")) {
            assertThrows(Exception::class.java) { ShelfOrder.decode(value) }
        }
    }
}
