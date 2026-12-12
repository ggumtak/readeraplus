package com.ggumtak.readeraplus

import android.app.AlertDialog
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.ggumtak.readeraplus.data.Library
import com.ggumtak.readeraplus.data.LibrarySchema
import com.ggumtak.readeraplus.ui.settings.SettingsActivity
import com.ggumtak.readeraplus.update.UpdateInfo
import java.io.File
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

private fun input(name: String) = File(checkNotNull(System.getProperty("shots")), name)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "ko-w320dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpdateMenuTest {
    @Test fun oldMenuOffersCandidateWithoutInstalling() {
        check(BuildConfig.VERSION_CODE == 221)
        val book = Library.addOrUpdateFile(input("keep.txt").apply { writeText("Example chapter\n".repeat(300)) })!!
        Library.savePosition(book.id, 0, 77, .2f, 1000L)
        Library.setFavorite(book.id, true)
        val json = JSONObject(input("feed.json").readText())
        val candidate = json.getJSONArray("assets").getJSONObject(0)
        val version = candidate.getString("name").substringAfter('-').substringBefore('.').toInt()
        val latest = checkNotNull(UpdateInfo.parse(json.toString(), 221))
        check(latest.build == version && latest.sha256 == candidate.getString("digest").removePrefix("sha256:"))
        check(!UpdateInfo.isNewer(latest, version))
        check(UpdateInfo.parse(json.put("draft", true).toString(), 221) == null)
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        fun labels(v: View): List<TextView> = when (v) {
            is TextView -> listOf(v)
            is ViewGroup -> (0 until v.childCount).flatMap { labels(v.getChildAt(it)) }
            else -> emptyList()
        }
        val row = labels(a.window.decorView).single { it.text.toString() == "업데이트 확인" }
        check(((row.parent as View).parent as View).performClick())
        val loop = Shadows.shadowOf(Looper.getMainLooper())
        for (i in 0..150) {
            loop.idle()
            if (ShadowDialog.getLatestDialog()?.isShowing == true) break
            Thread.sleep(30)
        }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val message = labels(dialog.window!!.decorView).single { it.text.contains("빌드 $version · 현재 221") }
        input("offer.txt").writeText(message.text.toString())
        check(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick())
        check(Library.book(book.id)!!.posOffset == 77)
        input("id").writeText(book.id.toString())
        val db = Library.db()
        db.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { check(it.moveToFirst() && it.getInt(0) == 0) }
        File(db.path!!).copyTo(input("previous.db"), overwrite = true)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class ReopenShelfTest {
    @Test fun candidateReopensDatabaseWrittenBy221() {
        val c = RuntimeEnvironment.getApplication()
        val path = c.getDatabasePath(LibrarySchema.DB_NAME)
        path.parentFile!!.mkdirs()
        input("previous.db").copyTo(path)
        Library.init(c)
        val b = checkNotNull(Library.book(input("id").readText().toLong()))
        check(b.favorite && b.posOffset == 77 && File(b.path).canonicalFile == input("keep.txt").canonicalFile)
        check(File(b.path).readText() == "Example chapter\n".repeat(300))
    }
}
