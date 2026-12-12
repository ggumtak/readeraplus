package com.ggumtak.readeraplus

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.ggumtak.readeraplus.data.Library
import com.ggumtak.readeraplus.data.LibraryQuery
import com.ggumtak.readeraplus.data.PreviousSchema
import com.ggumtak.readeraplus.reader.ReaderActivity
import com.ggumtak.readeraplus.settings.*
import com.ggumtak.readeraplus.sync.*
import com.ggumtak.readeraplus.ui.library.LibraryActivity
import com.ggumtak.readeraplus.ui.library.LibraryImport
import com.ggumtak.readeraplus.ui.settings.SettingsActivity
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.launch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [PdfDocumentBridge::class, PdfPageBridge::class], qualifiers = "ko-w320dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RenderTest {
    private val root = File(System.getProperty("shots"))

    private fun views(v: View): List<View> = listOf(v) +
        if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun waitFor(ready: () -> Boolean) {
        repeat(150) {
            Thread.sleep(40)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (ready()) return
        }
        error("Timed out waiting for activity")
    }

    private fun label(a: Activity, text: String): TextView {
        fun find() = views(a.window.decorView).filterIsInstance<TextView>().firstOrNull { it.text.contains(text) }
        waitFor { find() != null }
        return checkNotNull(find())
    }

    private fun shot(a: Activity, name: String) {
        val view = a.findViewById<ViewGroup>(android.R.id.content)!!
        fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
        view.measure(exact(320), exact(560))
        view.layout(0, 0, 320, 560)
        val b = Bitmap.createBitmap(320, 560, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(b))
        File(root, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun connect(c: Application) = c.getSharedPreferences("reading_sync", 0).apply {
        edit().putString("account", "A").putString("user", "test")
            .putBoolean("dav", true).putBoolean("files", true).commit()
    }

    @Test fun libraryToReader() {
        val c = RuntimeEnvironment.getApplication()
        val prefs = connect(c)
        val l = Robolectric.buildActivity(LibraryActivity::class.java).setup().get()
        val button = label(l, "동기화 서재")
        shot(l, "library")
        button.performClick()
        val intent = Shadows.shadowOf(l).nextStartedActivity
        check(intent.getStringExtra("page") == SettingsActivity.PAGE_SYNC)
        val s = Robolectric.buildActivity(SettingsActivity::class.java, intent).setup().get()
        val dir = LibraryImport.booksDir(c)
        val local = Library.addOrUpdateFile(File(root, "sample.epub").copyTo(File(dir, "renamed.epub")))!!
        Library.savePosition(local.id, 0, 25, .1f, 1000L)
        label(s, "불러오기").performClick()
        val row = label(s, "바다의 기록")
        shot(s, "sync")
        val items = CloudBooks.list(c)
        val e = items.single { it.item.name.endsWith("epub") }
        val d = items.single { it.item.name.endsWith("pdf") }
        check(e.local?.id == local.id && d.local == null)
        check(runCatching { CloudBooks.fetch(c, d.copy(owner = "wrong")) }.isFailure)
        check(runCatching { CloudBooks.fetch(c, d) { false } }.isFailure)
        CloudBooks.setEnabled(c, false)
        check(runCatching { CloudBooks.fetch(c, d) }.isFailure)
        CloudBooks.setEnabled(c, true)
        val other = File(dir, d.item.name).apply { writeBytes(ByteArray(d.item.size.toInt())) }
        // Simulate a truncated object, cancellation after writes, then an account switch.
        fun parts() = dir.listFiles()!!.filter { it.name.endsWith(".part") }
        File(root, "partial").createNewFile()
        check(runCatching { CloudBooks.fetch(c, d) }.isFailure)
        for (switch in listOf(false, true)) {
            var triggered = false
            val attempt = runCatching {
                CloudBooks.fetch(c, d) {
                    if (parts().any { it.length() > 0 }) {
                        triggered = true
                        if (switch) prefs.edit().putString("account", "B").commit()
                    }
                    switch || !triggered
                }
            }
            prefs.edit().putString("account", "A").commit()
            check(triggered && attempt.isFailure && parts().isEmpty())
            assertEquals(listOf(local.id), Library.books(LibraryQuery(), LibrarySort.RECENT).map { it.id })
            assertEquals(25, Library.book(local.id)!!.posOffset)
        }
        val pdfRow = label(s, "달 관찰 일지")
        // Hold the disk lane. Main must still process cancellation and the retry.
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val held = s.scope.launch {
            ShelfIO.read {
                started.countDown()
                check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
            }.getOrThrow()
        }
        // The launcher may have already requested storage permission.
        val beforeClick = Shadows.shadowOf(s).peekNextStartedActivity()
        try {
            waitFor { started.count == 0L }
            check((pdfRow.parent.parent as View).performClick())
            // The click itself must publish progress, even before the disk lane is free.
            check(views(s.window.decorView).filterIsInstance<TextView>().any {
                it.isShown && it.text.startsWith("받는 중")
            })
            val cancel = label(s, "취소")
            check(cancel.isShown && cancel.performClick())
            label(s, "취소했습니다")
            check(parts().isEmpty()) { "leftover parts: ${parts()}" }
            check(Shadows.shadowOf(s).peekNextStartedActivity() == beforeClick) { "unexpected launch" }
        } finally { release.countDown() }
        val drained = s.scope.launch { ShelfIO.read { Unit }.getOrThrow() }
        waitFor { held.isCompleted && drained.isCompleted }
        check(parts().isEmpty() && Shadows.shadowOf(s).peekNextStartedActivity() == beforeClick)
        assertEquals(listOf(local.id), Library.books(LibraryQuery(), LibrarySort.RECENT).map { it.id })
        (pdfRow.parent.parent as View).performClick()
        var pdfLaunch: android.content.Intent? = null
        waitFor {
            pdfLaunch = Shadows.shadowOf(s).nextStartedActivity
            pdfLaunch?.component?.className?.endsWith(".PdfActivity") == true
        }
        val pdf = CloudBooks.fetch(c, d)
        assertArrayEquals(File(root, "sample.pdf").readBytes(), File(pdf.path).readBytes())
        assertArrayEquals(ByteArray(d.item.size.toInt()), other.readBytes())
        val found = CloudBooks.fetch(c, e)
        assertEquals(local.id, found.id)
        assertEquals(25, found.posOffset)
        assertEquals(3, ReadingSync.open(c, pdf)?.opening?.section)
        assertEquals(1800, ReadingSync.open(c, found)?.opening?.offset)
        ReadingSync.moveFirst(c, found, "A")
        ReadingSync.moveFirst(c, pdf, "A")
        ReadingSync.refreshOrder(c)
        prefs.edit().remove("order.v1").commit()
        ReadingSync.refreshOrder(c)
        assertEquals(pdf.id, Library.books(LibraryQuery(), LibrarySort.MANUAL).first().id)
        (row.parent.parent as View).performClick()
        var read: android.content.Intent? = null
        waitFor {
            read = Shadows.shadowOf(s).nextStartedActivity
            read?.component?.className == ReaderActivity::class.java.name
        }
        Settings.saveApp(Settings.app.copy(einkMode = EINK_MODE_HD))
        val r = Robolectric.buildActivity(ReaderActivity::class.java, checkNotNull(read)).setup().get()
        repeat(35) { Thread.sleep(40); Shadows.shadowOf(Looper.getMainLooper()).idle() }
        shot(r, "reader")
        RuntimeEnvironment.setQualifiers("+night")
        RuntimeEnvironment.setFontScale(1.6f)
        val dark = Robolectric.buildActivity(SettingsActivity::class.java, intent).setup().get()
        label(dark, "불러오기").performClick()
        label(dark, "바다의 기록")
        shot(dark, "large-night")
        val pdfActivity = Robolectric.buildActivity(com.ggumtak.readeraplus.reader.pdf.PdfActivity::class.java,
            checkNotNull(pdfLaunch)).setup().get()
        repeat(35) { Thread.sleep(40); Shadows.shadowOf(Looper.getMainLooper()).idle() }
        val current = pdfActivity.javaClass.getDeclaredField("current").apply { isAccessible = true }
        assertEquals(3, current.getInt(pdfActivity))
        shot(pdfActivity, "pdf")
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class UpgradeRenderTest {
    @Test
    fun existingInstallation() {
        val c = RuntimeEnvironment.getApplication()
        val f = File(System.getProperty("shots"), "sample.epub")
        c.openOrCreateDatabase(PreviousSchema.DB_NAME, 0, null).use { db ->
            PreviousSchema.CREATE_ALL.forEach { db.execSQL(it) }
            db.version = PreviousSchema.DB_VERSION
            db.execSQL("INSERT INTO books(id,path,file_name,size,mtime,format,pos_offset,favorite) " +
                "VALUES(42,?,'old.epub',?,?,'EPUB',77,1)", arrayOf(f.path, f.length(), f.lastModified()))
        }
        val prefs = c.getSharedPreferences("reading_sync", 0)
        prefs.edit().putString("account", "A").putString("user", "test").putBoolean("dav", true).commit()
        val doc = "pr1_" + f.bookHash()
        val offline = SyncRecord(UUID.randomUUID().toString(), SyncPoint(0, 77, .01f, ""))
        val pending = JSONObject().put("base", "old").put("record", offline.encode())
        prefs.edit().putString("pending.$doc", pending.toString()).putString("book.42", doc).commit()
        Library.init(c)
        val book = Library.book(42)!!
        check(book.favorite && book.posOffset == 77)
        assertEquals(1800, ReadingSync.open(c, book)?.opening?.offset)
        assertEquals(doc to offline, ReadingSync.conflicts(c).single())
        assertTrue(Library.book(42)!!.favorite)
    }
}

// API 29's native PdfRenderer is absent on the JVM. Use the actual fixture pages rasterized
// with Poppler. PdfActivity, its position lookup, page selection and viewport remain unchanged.
private fun pages() = File(System.getProperty("shots")).listFiles()!!.filter { it.name.startsWith("page-") }.sorted()

@Implements(PdfRenderer::class)
class PdfDocumentBridge {
    companion object {
        @JvmStatic @Implementation fun nativeGetPageCount(document: Long) = pages().size
        @JvmStatic @Implementation fun nativeOpenPageAndGetSize(document: Long, index: Int, point: Point): Long {
            PdfCalls.opens.incrementAndGet()
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(pages()[index].path, opts)
            point.set(opts.outWidth, opts.outHeight)
            return index + 1L
        }
    }
}

@Implements(PdfRenderer.Page::class)
class PdfPageBridge {
    @RealObject lateinit var page: PdfRenderer.Page
    @Implementation fun render(target: Bitmap, clip: Rect?, transform: Matrix?, mode: Int) {
        PdfCalls.renders.incrementAndGet()
        val bitmap = checkNotNull(BitmapFactory.decodeFile(pages()[page.index].path))
        PdfCalls.decodeBytes.set(bitmap.allocationByteCount)
        val canvas = Canvas(target)
        if (clip != null) canvas.clipRect(clip)
        canvas.drawBitmap(bitmap, transform ?: Matrix(), null)
        bitmap.recycle()
    }
}

object PdfCalls {
    val decodeBytes = java.util.concurrent.atomic.AtomicInteger()
    val opens = java.util.concurrent.atomic.AtomicInteger()
    val renders = java.util.concurrent.atomic.AtomicInteger()
}
