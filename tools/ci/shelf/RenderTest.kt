package com.ggumtak.readeraplus

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "ko-w320dp-h600dp-mdpi")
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
        waitFor { Shadows.shadowOf(s).peekNextStartedActivity() != null }
        val read = Shadows.shadowOf(s).nextStartedActivity
        check(read.component!!.className.endsWith("ReaderActivity"))
        Settings.saveApp(Settings.app.copy(einkMode = EINK_MODE_HD))
        val r = Robolectric.buildActivity(ReaderActivity::class.java, read).setup().get()
        repeat(35) { Thread.sleep(40); Shadows.shadowOf(Looper.getMainLooper()).idle() }
        shot(r, "reader")
        RuntimeEnvironment.setQualifiers("+night")
        RuntimeEnvironment.setFontScale(1.6f)
        val dark = Robolectric.buildActivity(SettingsActivity::class.java, intent).setup().get()
        label(dark, "불러오기").performClick()
        label(dark, "바다의 기록")
        shot(dark, "large-night")
    }

    @Test @Config(application = Application::class)
    fun existingInstallation() {
        val c = RuntimeEnvironment.getApplication()
        val f = File(root, "sample.epub")
        c.openOrCreateDatabase(PreviousSchema.DB_NAME, 0, null).use { db ->
            PreviousSchema.CREATE_ALL.forEach { db.execSQL(it) }
            db.version = PreviousSchema.DB_VERSION
            db.execSQL("INSERT INTO books(id,path,file_name,size,mtime,format,pos_offset,favorite) " +
                "VALUES(42,?,'old.epub',?,?,'EPUB',77,1)", arrayOf(f.path, f.length(), f.lastModified()))
        }
        val prefs = connect(c)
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
