package com.ggumtak.readeraplus

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.ConnectivityManager
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings.Global
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.ggumtak.readeraplus.data.*
import com.ggumtak.readeraplus.format.DocPosition
import com.ggumtak.readeraplus.reader.ReaderActivity
import com.ggumtak.readeraplus.reader.pdf.PdfActivity
import com.ggumtak.readeraplus.reader.pdf.PdfPageView
import com.ggumtak.readeraplus.settings.*
import com.ggumtak.readeraplus.sync.ReadingSync
import com.ggumtak.readeraplus.sync.bookHash
import com.ggumtak.readeraplus.ui.library.LibraryActivity
import com.ggumtak.readeraplus.ui.settings.SettingsActivity
import org.json.JSONObject
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContextImpl
import java.io.File
import java.net.DatagramSocket
import java.net.Socket
import java.net.SocketException

/** Runs once per test JVM, before Robolectric or the app are initialized. */
object OfflineRunner {
    @Suppress("DEPRECATION")
    @JvmStatic fun main(args: Array<String>) {
        Socket.setSocketImplFactory { throw SocketException("Offline test: TCP disabled") }
        DatagramSocket.setDatagramSocketImplFactory { throw SocketException("Offline test: UDP disabled") }
        org.junit.runner.JUnitCore.main(*args)
    }
}

private fun fixture(name: String) = File(System.getProperty("shots"), name)
private const val uriAuthority = "local.synthetic"
private val document = Uri.parse("content://$uriAuthority/shelf.prlib")
private const val pdfTitle = "한밤의 달"
private const val epubTitle = "바다의 기록"

/** One local document. The test supplies the picker result, never a storage permission. */
class LocalDocument : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = "application/octet-stream"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        check(uri == document && mode in listOf("rw", "r"))
        return ParcelFileDescriptor.open(fixture("shelf.prlib"), ParcelFileDescriptor.parseMode(mode))
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = error("Unexpected delete")
    override fun insert(uri: Uri, values: ContentValues?): Uri = error("Unexpected insert")
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = error("Unexpected update")
}

// Keep tablet book and PDF sidecar paths constant across processes. No rewriting of the saved database.
@Implements(className = "android.app.ContextImpl", isInAndroidSdk = false)
class TabletFiles : ShadowContextImpl() {
    @Implementation protected fun getFilesDir() = fixture("tablet/files").apply { mkdirs() }
}

abstract class OfflineFlow {
    protected val c: Application get() = RuntimeEnvironment.getApplication()

    @Before fun disconnect() {
        val networks = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        Shadows.shadowOf(networks).apply {
            clearAllNetworks()
            setActiveNetworkInfo(null)
            setDefaultNetworkActive(false)
        }
        Global.putInt(c.contentResolver, Global.AIRPLANE_MODE_ON, 1)
        check(networks.activeNetwork == null && Global.getInt(c.contentResolver, Global.AIRPLANE_MODE_ON) == 1)
        Robolectric.setupContentProvider(LocalDocument::class.java, uriAuthority)
    }

    private fun labels(v: View): List<TextView> = when (v) {
        is TextView -> if (v.isShown) listOf(v) else emptyList()
        is ViewGroup -> (0 until v.childCount).flatMap { labels(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun TextView.plain() = text.toString().replace("\u2060", "")
    protected fun Activity.visibleText() = labels(window.decorView).joinToString(" / ") { it.plain() }
    protected fun Activity.await(ready: () -> Boolean) {
        repeat(250) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (ready()) return
            Thread.sleep(30)
        }
        error("Activity timeout: ${visibleText()}")
    }

    protected fun Activity.label(text: String): TextView {
        fun find() = labels(window.decorView).firstOrNull { it.plain() == text }
        await { find() != null }
        return checkNotNull(find())
    }

    protected fun Activity.tap(text: String) {
        val row = generateSequence<View>(label(text)) { it.parent as? View }.first { it.isClickable }
        check(row.isEnabled && row.performClick())
    }

    protected fun transferPage() = Robolectric.buildActivity(SettingsActivity::class.java).setup().get().apply {
        tap("백업·복원")
        tap("오프라인 이전")
    }

    protected fun SettingsActivity.picked(create: Boolean) {
        val request = Shadows.shadowOf(this).nextStartedActivityForResult
        check(request.intent.action == if (create) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT)
        check(request.intent.hasCategory(Intent.CATEGORY_OPENABLE))
        check(request.intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        if (create) {
            check(request.intent.getStringExtra(Intent.EXTRA_TITLE)!!.endsWith(".prlib"))
            check(fixture("shelf.prlib").createNewFile())
        }
        Shadows.shadowOf(this).callOnActivityResult(request.requestCode, Activity.RESULT_OK, Intent().setData(document))
    }

    protected fun Activity.shot(name: String) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val view = findViewById<ViewGroup>(android.R.id.content)!!
        fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
        view.measure(exact(320), exact(560))
        view.layout(0, 0, 320, 560)
        val bitmap = Bitmap.createBitmap(320, 560, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        fixture("$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    protected fun verifyTablet() {
        check(ReadingSync.owner(c) == null)
        check(!Settings.raw().contains("test.sensitive"))
        val books = Library.books(LibraryQuery(), LibrarySort.MANUAL)
        check(books.map { it.title } == listOf(pdfTitle, epubTitle)) { books.toString() }
        check(Settings.app.librarySort == LibrarySort.MANUAL)
        check(Settings.reader.fontSizeSp == 23.5f && Settings.userStyles.single().name == "이전 스타일")
        val (pdf, epub) = books
        check(File(pdf.path).bookHash() == fixture("sample.pdf").bookHash())
        check(File(epub.path).bookHash() == fixture("sample.epub").bookHash())
        check(pdf.posSection == 3 && epub.posOffset == 1800 && epub.favorite && pdf.toRead)
        check(epub.review == "다시 읽기" && epub.readingSeconds == 240L)
        check(Library.bookmarks(epub.id).single().note == "조수 메모")
        val quote = Library.quotes(epub.id).single()
        check(quote.style == 1 && quote.text == "Ocean" && quote.note == "문장 메모")
        check(ReadingLog.summary(20261111, 20261111) == LogTotals(240, 8, 700, 1))
        val shelf = Library.collections().single()
        check(shelf.name == "탐구" && books.all { shelf.id in Library.collectionsOf(it.id) })
        check(Library.groups(Shelf.SERIES).single().count == 2)
        check(Library.groups(Shelf.FOLDERS).map { File(it.key).name }.toSet() == setOf("달", "바다"))
        val notes = JSONObject(PdfNoteFiles.readText(c, pdf.id)!!)
        check(notes.getJSONArray("bookmarks").getInt(0) == 3)
        check(notes.getJSONObject("pages").getJSONArray("3").length() == 1)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "ko-w320dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineExportTest : OfflineFlow() {
    @Test fun createDocumentFromPhone() {
        fun add(name: String) = checkNotNull(Library.addOrUpdateFile(fixture(name)))
        fixture("sample.epub").copyTo(fixture("바다/sample.epub"), overwrite = true)
        fixture("sample.pdf").copyTo(fixture("달/sample.pdf"), overwrite = true)
        val epub = add("바다/sample.epub")
        val pdf = add("달/sample.pdf")
        fixture("missing.txt").apply { writeText("temporary".repeat(300)); add(name); check(delete()) }
        add("protected.epub")
        Library.updateMeta(epub.id, epubTitle, "하늘", "자연", 1f)
        Library.updateMeta(pdf.id, pdfTitle, "하늘", "자연", 2f)
        Library.addToCollection(listOf(epub.id, pdf.id), Library.createCollection("탐구").id)
        Library.setFavorite(epub.id, true)
        Library.setToRead(pdf.id, true)
        Library.setReview(epub.id, "다시 읽기")
        Library.savePosition(epub.id, 0, 1800, 0.3f, 1000)
        Library.savePosition(pdf.id, 3, 0, 0.3f, 1000)
        Library.addReadingTime(epub.id, 240)
        ReadingLog.add(epub.id, 20261111, 240, 8, 700)
        Library.updateBookmarkNote(Library.addBookmark(epub.id, 0, 100, "Ocean").id, "조수 메모")
        Library.addQuote(epub.id, 0, 0, 5, "Ocean", "문장 메모", 1)
        check(PdfNoteFiles.writeText(c, pdf.id,
            """{"v":1,"bookmarks":[3],"pages":{"3":[{"t":0,"c":-16777216,"w":1.2,"p":[38,197,130,197]}]}}"""))
        Settings.saveReader(Settings.reader.copy(fontSizeSp = 23.5f))
        Settings.saveUserStyles(listOf(UserStyle.from("이전 스타일", Settings.reader)))
        Settings.saveApp(Settings.app.copy(librarySort = LibrarySort.MANUAL))
        check(Settings.raw().edit().putString("test.sensitive", "PRIVATE_SENTINEL").commit())
        ReadingSync.moveFirst(c, pdf, null)
        transferPage().apply {
            shot("start")
            tap("이전 파일 만들기")
            label("내보내기 미리보기")
            check(visibleText().contains("원본 없음") && visibleText().contains("제외"))
            shot("export")
            tap("저장 위치 선택")
            picked(true)
            label("내보내기 완료")
        }
        check(!fixture("shelf.prlib").readText(Charsets.ISO_8859_1).contains("PRIVATE_SENTINEL"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [TabletFiles::class], qualifiers = "ko-w320dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineImportTest : OfflineFlow() {
    @Test fun previewBeforeWritingToEmptyTablet() {
        check(Library.countBooks(LibraryQuery()) == 0)
        transferPage().apply {
            tap("이전 파일 열기")
            picked(false)
            label("가져오기 미리보기")
            check(Library.countBooks(LibraryQuery()) == 0)
            shot("preview")
            tap("취소")
            check(Library.countBooks(LibraryQuery()) == 0)
            tap("이전 파일 열기")
            picked(false)
            label("가져오기 미리보기")
            tap("읽기 설정 적용")
            tap("가져오기")
            label("가져오기 완료")
            shot("complete")
        }
        verifyTablet()
        val db = Library.db()
        db.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { check(it.moveToFirst() && it.getInt(0) == 0) }
        File(db.path!!).copyTo(fixture("tablet/library.db"))
        check(Settings.raw().edit().commit())
        check(c.getSharedPreferences("reading_sync", 0).edit().commit())
        check(c.getSharedPreferences("offline_order", 0).edit().commit())
        check(File(c.dataDir, "shared_prefs").copyRecursively(fixture("tablet/shared_prefs")))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class,
    shadows = [TabletFiles::class, PdfDocumentBridge::class, PdfPageBridge::class], qualifiers = "ko-w320dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineRestartTest : OfflineFlow() {
    @Test fun openImportedBooksAfterProcessRestart() {
        // The import JVM is gone. Restore only tablet files before calling actual App.onCreate.
        fixture("tablet/library.db").copyTo(c.getDatabasePath(LibrarySchema.DB_NAME))
        check(fixture("tablet/shared_prefs").copyRecursively(File(c.dataDir, "shared_prefs")))
        val app = App()
        Shadows.shadowOf(app).callAttach(c)
        app.onCreate()
        verifyTablet()
        val library = Robolectric.buildActivity(LibraryActivity::class.java).setup().get()
        library.label(pdfTitle)
        // The existing scan panel stays visible without a grant. Opening restored books must still work.
        check(library.visibleText().contains("오프라인 이전으로 가져온 책은 바로 읽을 수 있습니다."))
        library.shot("library")
        fun launch(title: String, type: Class<out Activity>): Intent {
            library.tap(title)
            var intent: Intent? = null
            library.await {
                intent = Shadows.shadowOf(library).nextStartedActivity
                intent?.component?.className == type.name
            }
            return checkNotNull(intent)
        }
        val pdf = Robolectric.buildActivity(PdfActivity::class.java, launch(pdfTitle, PdfActivity::class.java)).setup().get()
        val view = PdfActivity::class.java.getDeclaredField("pageView").apply { isAccessible = true }.get(pdf) as PdfPageView
        pdf.await { view.page == 3 }
        pdf.shot("pdf")
        val reader = Robolectric.buildActivity(ReaderActivity::class.java, launch(epubTitle, ReaderActivity::class.java)).setup().get()
        val onPage = ReaderActivity::class.java.getDeclaredMethod("isOnCurrentPage", DocPosition::class.java)
            .apply { isAccessible = true }
        reader.await { onPage.invoke(reader, DocPosition(0, 1800)) == true }
        reader.shot("epub")
    }
}
