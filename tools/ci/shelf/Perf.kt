package com.ggumtak.readeraplus

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import com.ggumtak.readeraplus.data.*
import com.ggumtak.readeraplus.reader.ReaderActivity
import com.ggumtak.readeraplus.reader.pdf.*
import com.ggumtak.readeraplus.settings.*
import com.ggumtak.readeraplus.sync.*
import com.ggumtak.readeraplus.ui.library.LibraryActivity
import com.ggumtak.readeraplus.ui.library.CoverLoader
import java.io.File
import java.util.concurrent.FutureTask
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [PdfDocumentBridge::class, PdfPageBridge::class], qualifiers = "ko-w320dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class PerfBase {
    private val root = File(checkNotNull(System.getProperty("shots")))
    private val out = File(root, "results.tsv")
    private val loop by lazy { Shadows.shadowOf(Looper.getMainLooper()) }
    private fun report(name: String, value: Number) {
        out.appendText(listOf(javaClass.simpleName, name, value).joinToString("\t") + "\n")
    }
    private fun waitUntil(test: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (!test()) {
            check(System.nanoTime() < deadline) { "Timed out at ${out.readLines().lastOrNull()}" }
            Thread.sleep(1)
            loop.idle()
        }
    }
    private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    private fun stat(file: String, key: String) = File("/proc/self/$file").readLines()
        .first { it.startsWith("$key:") }.substringAfter(':').trim().substringBefore(' ').toLong()
    private fun draw(a: Activity, canvas: Canvas) = a.findViewById<View>(android.R.id.content)!!.draw(canvas)
    private fun timed(label: String, block: () -> Unit) {
        val bytes = stat("io", "rchar")
        val start = System.nanoTime()
        block()
        report(label, (System.nanoTime() - start) / 1e6)
        report("$label.readMiB", (stat("io", "rchar") - bytes) / 1048576.0)
    }

    private fun fixtureHash(file: File): String {
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        file.inputStream().use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                sha.update(buf, 0, n)
            }
        }
        return sha.digest().hex()
    }

    @Test fun measure() {
        val c = RuntimeEnvironment.getApplication()
        val prefs = c.getSharedPreferences("reading_sync", 0)
        prefs.edit().putString("user", "test").putString("account", "A")
            .putBoolean("dav", true).putBoolean("files", true).commit()
        val db = Library.db()
        val files = File(root, "library").listFiles()!!.sorted()
        db.beginTransaction()
        try {
            for (f in files) db.execSQL("INSERT INTO books(path,file_name,title,size,mtime,format) VALUES(?,?,?,?,?,?)",
                arrayOf(f.path, f.name, f.name, f.length(), f.lastModified(), f.extension.uppercase()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val canvas = Canvas(Bitmap.createBitmap(320, 560, Bitmap.Config.ARGB_8888))
        report("appCreate", System.getProperty("appNanos").toLong() / 1e6)
        lateinit var a: LibraryActivity
        timed("launcher") {
            a = Robolectric.buildActivity(LibraryActivity::class.java).setup().get()
            waitUntil { (a.field("shownRows") as List<*>).size == files.size }
            loop.idle()
            draw(a, canvas)
        }
        repeat(3) {
            timed("recent") { check(Library.books(LibraryQuery(), LibrarySort.RECENT).size == 1024) }
        }
        val list = listOf("listView", "gridView").map { a.field(it) as android.widget.AbsListView }
            .first { it.isShown && it.count == files.size }
        loop.idle()
        repeat(128) { i ->
            val start = System.nanoTime()
            list.scrollListBy(list.height * 3 / 4)
            loop.idle()
            draw(a, canvas)
            if (i == 127) check(list.firstVisiblePosition >= 100) { "Only reached ${list.firstVisiblePosition}, height ${list.height}" }
            report("scroll", (System.nanoTime() - start) / 1e6)
        }
        report("scroll.last", list.lastVisiblePosition)
        val covers = CoverLoader.field("cache") as android.util.LruCache<*, *>
        val item = FileShelf.open(c, checkNotNull(AccountVault.read(c))).list().single { it.name == "receive.epub" }
        val entry = CloudBooks.Entry(item, null, "A")
        for (ext in listOf("epub", "pdf")) {
            val book = Library.addOrUpdateFile(File(root, "sample.$ext"))!!
            val pdf = ext == "pdf"
            if (pdf) { PdfCalls.opens.set(0); PdfCalls.renders.set(0) }
            val type = if (pdf) PdfActivity::class.java else ReaderActivity::class.java
            val intent = Intent(c, type).putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
            lateinit var activity: Activity
            lateinit var view: PdfPageView
            timed("$ext.open") {
                activity = Robolectric.buildActivity(type, intent).setup().get()
                if (pdf) view = activity.field("pageView") as PdfPageView
                waitUntil { if (pdf) view.page >= 0 else activity.field("curLayout") != null }
                draw(activity, canvas)
            }
            fun turn() {
                if (pdf) {
                    val before = view.page
                    type.getDeclaredMethod("turn", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(activity, 1)
                    view.finishMotion()
                    waitUntil { view.page > before }
                } else {
                    val r = activity as ReaderActivity
                    val pos = r.currentPosition()
                    check(r.nextPage())
                    waitUntil { r.currentPosition() != pos }
                }
                draw(activity, canvas)
            }
            timed("$ext.firstTurn") { turn() }
            repeat(2) { turn() }
            for (load in if (System.getProperty("busyFirst").toBoolean()) listOf(true, false) else listOf(false, true)) {
                val name = "$ext." + if (load) "busy" else "idle"
                val dir = com.ggumtak.readeraplus.ui.library.LibraryImport.booksDir(c)
                val task = FutureTask { CloudBooks.fetch(c, entry) }
                val begin = System.nanoTime()
                if (load) {
                    Thread(task).start()
                    waitUntil { task.isDone || dir.listFiles()!!.any { it.name.endsWith(".part") && it.length() > 0 } }
                    report("$ext.firstWrite", (System.nanoTime() - begin) / 1e6)
                }
                var pageBytes = 0L
                var coverBytes = 0
                PdfCalls.decodeBytes.set(0)
                var heap = 0L
                val runtime = Runtime.getRuntime()
                repeat(32) {
                    loop.idle()
                    if (load) check(!task.isDone)
                    val start = System.nanoTime()
                    turn()
                    report("$name.turn", (System.nanoTime() - start) / 1e6)
                    coverBytes = maxOf(coverBytes, covers.size())
                    if (pdf) {
                        val cache = activity.field("cache") as Map<*, *>
                        pageBytes = maxOf(pageBytes, cache.values.sumOf {
                            (it as PdfPageView.PageImage).bitmap.allocationByteCount.toLong()
                        })
                    }
                    heap = maxOf(heap, runtime.totalMemory() - runtime.freeMemory())
                    Thread.sleep(6)
                }
                report("$name.pageBytes", pageBytes)
                report("$name.coverBytes", coverBytes)
                report("$name.decodeBytes", PdfCalls.decodeBytes.get())
                report("$name.heapMiB", heap / 1048576.0)
                if (load) {
                    val received = task.get()
                    report("$ext.fetch", (System.nanoTime() - begin) / 1e6)
                    check(fixtureHash(File(received.path)) == entry.item.hash)
                    Library.remove(received.id, true)
                }
            }
        }
        report("pdf.nativeOpens", PdfCalls.opens.get())
        report("pdf.renders", PdfCalls.renders.get())

        val order = files.take(32).fold(ShelfOrder()) { o, f -> o.front(fixtureHash(f), f.length()) }
        prefs.edit().putString("order.v1", order.encode()).commit()
        repeat(3) {
            timed("manual") { check(Library.books(LibraryQuery(), LibrarySort.MANUAL).first().fileName == files[31].name) }
            timed("cloud") { check(CloudBooks.list(c).count { it.local != null } == 34) }
        }

        // Same abort path on 221 (no per-request cancel) and both PR versions.
        // Measure after all reader tests so this extra transfer cannot warm them.
        val dir = com.ggumtak.readeraplus.ui.library.LibraryImport.booksDir(c)
        fun parts() = dir.listFiles()!!.filter { it.name.endsWith(".part") }
        fun ids() = Library.books(LibraryQuery(), LibrarySort.RECENT).map { it.id }.sorted()
        val before = ids()
        check(parts().isEmpty())
        val interrupted = FutureTask { runCatching { CloudBooks.fetch(c, entry) }.exceptionOrNull() }
        Thread(interrupted).start()
        waitUntil { interrupted.isDone || parts().any { it.length() >= 1048576L } }
        check(!interrupted.isDone)
        val cancel = System.nanoTime()
        CloudBooks.setEnabled(c, false)
        check(interrupted.get(10, java.util.concurrent.TimeUnit.SECONDS) is IllegalStateException)
        check(parts().isEmpty())
        report("cancel", (System.nanoTime() - cancel) / 1e6)
        check(ids() == before)
        CloudBooks.setEnabled(c, true)
        val retry = CloudBooks.fetch(c, entry)
        check(fixtureHash(File(retry.path)) == entry.item.hash)
        Library.remove(retry.id, true)
        check(ids() == before && parts().isEmpty())
    }
}

class ShelfPerfA : PerfBase()
class ShelfPerfB : PerfBase()
class ShelfPerfC : PerfBase()
