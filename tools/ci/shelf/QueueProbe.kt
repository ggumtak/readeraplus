package com.ggumtak.readeraplus.sync

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

/** Same IO lane and held stream for both versions. Never run during a timing round. */
fun main() = runBlocking {
    val io = Dispatchers.IO.limitedParallelism(1)
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val pulse = CountDownLatch(1)
    val caller = CompletableDeferred<Thread>()
    val task = async(io) {
        caller.complete(Thread.currentThread())
        val stream = {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        ShelfIO.read { stream() }.getOrThrow()
    }
    try {
        check(started.await(3, TimeUnit.SECONDS))
        val probe = launch(io) { pulse.countDown() }
        val free = pulse.await(500, TimeUnit.MILLISECONDS)
        val trace = caller.await().stackTrace.filter {
            it.className.endsWith("ShelfIO") || it.methodName == "join"
        }
        println("pulseBeforeRelease=$free callerStack=$trace")
        check(free == System.getProperty("expected").toBoolean())
        release.countDown()
        task.await()
        probe.join()
    } finally { release.countDown() }
}
