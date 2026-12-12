package com.ggumtak.readeraplus.sync

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class ShelfIOTest {
    @Test fun streamChecksFinalByteCountDigestAndCancellationAcrossBlocks() {
        val bytes = ByteArray(131079) { it.toByte() }
        val item = ShelfBook(MessageDigest.getInstance("SHA-256").digest(bytes).hex(), "large.pdf", bytes.size.toLong())
        val part = File.createTempFile("test", ".part")
        try {
            for (bad in listOf(bytes.copyOf(bytes.size - 1), bytes + 0, bytes.clone().apply { this[65536]++ })) {
                assertThrows(IllegalArgumentException::class.java) {
                    bad.inputStream().receiveVerified(item, part) { true }
                }
            }
            assertThrows(IllegalStateException::class.java) {
                bytes.inputStream().receiveVerified(item, part) { part.length() == 0L }
            }
            assertEquals(65536L, part.length())
            bytes.inputStream().receiveVerified(item, part) { true }
            assertArrayEquals(bytes, part.readBytes())
            assertEquals(item.hash, ShelfIO.hash(part) { true })
            assertEquals("00017f80ff", byteArrayOf(0, 1, 127, -128, -1).hex())
        } finally { part.delete() }
    }

    @Test fun queuedWorkRechecksConsentBeforeReading() {
        val clients = Executors.newFixedThreadPool(2)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requested = CountDownLatch(1)
        val consent = AtomicBoolean(true)
        val read = AtomicBoolean(false)
        try {
            val first = clients.submit<Int> {
                ShelfIO.run({ true }) {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    Thread.currentThread().priority
                }
            }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            val second = clients.submit<Throwable?> {
                runCatching {
                    ShelfIO.run({ consent.get().also { requested.countDown() } }) { read.set(true) }
                }.exceptionOrNull()
            }
            assertTrue(requested.await(10, TimeUnit.SECONDS))
            consent.set(false)
            release.countDown()
            assertTrue(first.get(10, TimeUnit.SECONDS) < Thread.NORM_PRIORITY)
            assertTrue(second.get(10, TimeUnit.SECONDS) is IllegalStateException)
            assertFalse(read.get())
        } finally {
            release.countDown()
            clients.shutdownNow()
        }
    }
}
