package com.ggumtak.readeraplus.sync

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Only bulk reads use this lane. Reader opens and position writes must never queue behind a download. */
internal object ShelfIO {
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8), { job ->
        Thread(job, "shelf-io").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 2
        }
    }).apply { allowCoreThreadTimeOut(true) }

    // Accessed only by the single worker. No per-file allocation for same-size candidates.
    private val scratch = ByteArray(64 * 1024)

    fun hash(file: File, active: () -> Boolean) = run(active) { file.bookHash(active, scratch) }

    fun <T> run(active: () -> Boolean, read: () -> T): T {
        check(active())
        // join keeps the caller's .part alive until the worker has closed the stream,
        // including when interrupted. The transfer's cancellation token is checked on every read.
        return try {
            CompletableFuture.supplyAsync({
                check(active())
                read()
            }, worker).join()
        } catch (e: CompletionException) {
            throw e.cause ?: e
        }
    }
}

internal fun InputStream.receiveVerified(book: ShelfBook, target: File, active: () -> Boolean) {
    val digest = MessageDigest.getInstance("SHA-256")
    var remaining = book.size
    val buffer = ByteArray(64 * 1024)
    target.outputStream().use { output ->
        while (true) {
            check(active())
            val n = read(buffer)
            if (n < 0) break
            require(n <= remaining)
            remaining -= n
            digest.update(buffer, 0, n)
            output.write(buffer, 0, n)
        }
    }
    check(active())
    require(remaining == 0L && digest.digest().hex() == book.hash)
}
