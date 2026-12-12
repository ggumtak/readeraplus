package com.ggumtak.readeraplus.sync

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class ShelfIOTest {
    @Test(timeout = 5000) fun stalledPageCannotHoldATransferOrBypassCancellation() {
        val bytes = ByteArray(3 * 65536) { it.toByte() }
        val item = ShelfBook(MessageDigest.getInstance("SHA-256").digest(bytes).hex(), "book.pdf", bytes.size.toLong())
        val part = File.createTempFile("test", ".part")
        try {
            PdfPageWork().use {
                assertThrows(IllegalStateException::class.java) {
                    bytes.inputStream().receiveVerified(item, part) { part.length() == 0L }
                }
                assertEquals(65536L, part.length())
                bytes.inputStream().receiveVerified(item, part) { true }
                val priority = PdfPageWork.Yield()
                var checks = 0
                assertThrows(IllegalStateException::class.java) {
                    part.bookHash(active = { ++checks < 2 }, priority = priority)
                }
                assertEquals(2, checks)
                assertEquals(item.hash, part.bookHash(priority = priority))
            }
        } finally { part.delete() }
    }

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
            assertEquals(item.hash, part.bookHash())
            assertEquals("00017f80ff", byteArrayOf(0, 1, 127, -128, -1).hex())
        } finally { part.delete() }
    }

    @Test fun waitingReleasesCallerAndCancelledOrRevokedWorkDoesNotRead() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val consent = AtomicBoolean(true)
        val read = AtomicBoolean(false)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            ShelfIO.read {
                started.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
                Thread.currentThread().name to Thread.currentThread().priority
            }.getOrThrow()
        }
        try {
            withTimeout(5000) { started.await() }
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
                ShelfIO.read { read.set(true) }
            }
            val revoked = async(start = CoroutineStart.UNDISPATCHED) {
                ShelfIO.read { check(consent.get()); read.set(true) }
            }
            // Only one caller thread. It must still be able to process a UI event
            // while the dedicated worker is blocked and other requests are queued.
            withTimeout(5000) { yield(); cancelled.cancelAndJoin() }
            consent.set(false)
            release.countDown()
            val (name, priority) = first.await()
            assertEquals("shelf-io", name)
            assertTrue(priority < Thread.NORM_PRIORITY)
            assertTrue(revoked.await().exceptionOrNull() is IllegalStateException)
            assertFalse(read.get())
        } finally { release.countDown() }
    }

    @Test fun boundedQueueDoesNotFallBackToCaller() = runBlocking {
        val release = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        try {
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                ShelfIO.read { started.complete(Unit); check(release.await(10, TimeUnit.SECONDS)) }.getOrThrow()
            }
            withTimeout(5000) { started.await() }
            val waiting = List(8) { launch(start = CoroutineStart.UNDISPATCHED) { ShelfIO.read { error("cancelled") } } }
            assertTrue(ShelfIO.read { error("caller") }.exceptionOrNull() is java.util.concurrent.RejectedExecutionException)
            waiting.forEach { it.cancelAndJoin() }
            release.countDown()
            first.join()
            assertEquals("retry", ShelfIO.read { "retry" }.getOrThrow())
        } finally { release.countDown() }
    }
}
