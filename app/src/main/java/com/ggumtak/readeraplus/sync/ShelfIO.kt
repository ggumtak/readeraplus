package com.ggumtak.readeraplus.sync

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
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

    /** Suspend once per operation. A cancelled queued request never opens a file.
     * The worker owns all streams and partial-file cleanup until the operation exits. */
    suspend fun <T> read(work: (active: () -> Boolean) -> T): Result<T> =
        suspendCancellableCoroutine { caller ->
            val task = Runnable {
                if (caller.isActive) caller.resume(runCatching { work { caller.isActive } })
            }
            try {
                worker.execute(task)
                caller.invokeOnCancellation { worker.remove(task) }
            } catch (full: RejectedExecutionException) {
                caller.resume(Result.failure(full))
            }
        }
}

/** A running PDF page, never a queued request. The renderer never waits on shelf IO. */
internal class PdfPageWork : AutoCloseable {
    private val done = CountDownLatch(1)

    private companion object {
        val current = AtomicReference<PdfPageWork?>()
    }

    init { current.set(this) }

    override fun close() {
        current.compareAndSet(this, null)
        done.countDown()
    }

    /** Per bulk operation. At most one short wait per page, even if rendering stalls. */
    class Yield {
        private var last: PdfPageWork? = null

        fun betweenBlocks() {
            val page = current.get() ?: return
            if (page === last) return
            last = page
            page.done.await(4, TimeUnit.MILLISECONDS)
        }
    }
}

internal fun InputStream.receiveVerified(book: ShelfBook, target: File, active: () -> Boolean) {
    val digest = MessageDigest.getInstance("SHA-256")
    val priority = PdfPageWork.Yield()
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
            if (remaining > 0) priority.betweenBlocks()
        }
    }
    check(active())
    require(remaining == 0L && digest.digest().hex() == book.hash)
}
