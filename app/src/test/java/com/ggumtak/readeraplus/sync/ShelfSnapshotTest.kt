package com.ggumtak.readeraplus.sync

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ShelfSnapshotTest {
    @Test fun displayHintCannotAuthorizeAnotherAccountOrAReplacedFile() {
        val f = File.createTempFile("snapshot", ".pdf")
        try {
            f.writeText("edition one")
            val stamp = f.lastModified()
            val hash = f.bookHash()
            val item = ShelfBook(hash, "cloud.pdf", f.length())
            assertEquals(hash, ShelfSnapshot("a") { true }.hash(f.path, item.size))
            var calls = 0
            val other = ShelfSnapshot("b") { ++calls < 3 }
            assertThrows(IllegalStateException::class.java) { other.hash(f.path, item.size) }
            Thread.sleep(10)
            f.writeText("edition two")
            check(f.setLastModified(stamp))
            val transfer = ShelfSnapshot("a") { true }
            assertFalse(transfer.matches(f.path, item))
            assertNotEquals(hash, transfer.hash(f.path, item.size))
            Thread.sleep(10)
            f.writeText("edition one")
            assertTrue(transfer.matches(f.path, item))
            assertThrows(IllegalStateException::class.java) { ShelfSnapshot("a") { false }.matches(f.path, item) }
        } finally { f.delete() }
    }
}
