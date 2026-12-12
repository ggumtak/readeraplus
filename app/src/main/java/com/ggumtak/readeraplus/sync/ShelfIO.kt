package com.ggumtak.readeraplus.sync

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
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
