package com.ggumtak.readeraplus

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import com.ggumtak.readeraplus.data.Library
import com.ggumtak.readeraplus.data.LibraryQuery
import com.ggumtak.readeraplus.settings.LibrarySort
import com.ggumtak.readeraplus.sync.*
import com.ggumtak.readeraplus.ui.library.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "ko-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PositionTest {
    private fun waitFor(done: () -> Boolean) {
        repeat(200) {
            Thread.sleep(25)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
        }
        error("Dialog did not settle")
    }

    private fun views(v: View): List<View> = listOf(v) +
        if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    @Test fun numericPlacementAndStaleSelection() {
        val c = RuntimeEnvironment.getApplication()
        RuntimeEnvironment.setFontScale(1.6f)
        val dir = LibraryImport.booksDir(c)
        val prefs = c.getSharedPreferences("reading_sync", 0)
        prefs.edit().putString("account", "A").putString("user", "test").putBoolean("dav", true).commit()
        val books = listOf("가을", "겨울", "여름").map { name ->
            Library.addOrUpdateFile(File(dir, "$name.txt").apply { writeText(name.repeat(512)) })!!
        }
        val a = Robolectric.buildActivity(LibraryActivity::class.java).setup().get()
        a.choosePosition(books.last())
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val move = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        waitFor { move.isEnabled }
        val view = dialog.window!!.decorView
        val field = views(view).filterIsInstance<EditText>().single()
        check(field.contentDescription.contains("1부터 3"))
        field.setText("4")
        move.performClick()
        check(dialog.isShowing && field.error != null)
        field.error = null
        field.setText("2")
        fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
        view.measure(exact(320), exact(440))
        view.layout(0, 0, 320, 440)
        val b = Bitmap.createBitmap(320, 440, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(b))
        File(System.getProperty("shots"), "position.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        move.performClick()
        waitFor { !dialog.isShowing }
        fun ids(sort: LibrarySort) = Library.books(LibraryQuery(), sort).map { it.id }
        assertEquals(listOf(books[0].id, books[2].id, books[1].id), ids(LibrarySort.MANUAL))
        assertEquals(books.map { it.id }, ids(LibrarySort.TITLE))
        val stale = ReadingSync.placement(c, books[1].id, "A") { true }
        ReadingSync.moveFirst(c, books[1], "A")
        val current = ReadingSync.order(c)
        assertThrows(Exception::class.java) { ReadingSync.moveTo(c, stale, 1) { true } }
        assertEquals(current, ReadingSync.order(c))
        val fresh = ReadingSync.placement(c, books[1].id, "A") { true }
        assertThrows(Exception::class.java) { ReadingSync.moveTo(c, fresh, 1) { false } }
        prefs.edit().putString("account", "B").commit()
        assertThrows(Exception::class.java) { ReadingSync.moveTo(c, fresh, 1) { true } }
        assertEquals(current, ReadingSync.order(c))
    }
}
