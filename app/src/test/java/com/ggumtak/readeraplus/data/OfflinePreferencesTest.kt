package com.ggumtak.readeraplus.data

import com.ggumtak.readeraplus.format.BookFormat
import com.ggumtak.readeraplus.settings.AppSettings
import com.ggumtak.readeraplus.settings.LibrarySort
import com.ggumtak.readeraplus.settings.ReaderSettings
import com.ggumtak.readeraplus.settings.UserStyle
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OfflinePreferencesTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val sizes = mapOf(a to 10L, b to 10L)

    private fun sample(): JSONObject {
        val reader = ReaderSettings(fontSizeSp = 24f, fontId = "user:private-font.ttf")
        val app = AppSettings(librarySort = LibrarySort.MANUAL, webSearchUrl = "private-url",
            ttsVoice = "private-voice", scanFolders = setOf("private-folder"), ttsRate = 1.2f)
        return OfflinePreferences.encode(reader, app, listOf(UserStyle.from("밤", reader)), linkedSetOf(b, a))
    }

    @Test fun typedReadingOptionsAndStyleTravelWithoutDeviceOrNetworkSettings() {
        val json = JSONObject(sample().toString())
        OfflinePreferences.validate(json, sizes)
        assertFalse(json.toString().contains("private-"))
        val target = AppSettings(webSearchUrl = "keep", scanFolders = setOf("here"))
        assertEquals(target.copy(librarySort = LibrarySort.MANUAL, ttsRate = 1.2f),
            SettingsJson.appFromJson(json.getJSONObject("app"), target))
        assertEquals(24f, SettingsJson.readerFromJson(json.getJSONObject("reader"), ReaderSettings()).fontSizeSp, 0f)
        assertEquals("밤", SettingsJson.userStylesFromJson(json)!!.single().name)
        assertEquals(b, json.getJSONArray("manualOrder").getString(0))
    }

    @Test fun rejectUnboundOrderRecordsAndUnsafePreferencesBeforeWriting() {
        for (key in listOf(a, "unknown")) {
            val json = sample()
            json.getJSONArray("manualOrder").put(0, key)
            assertThrows(IllegalArgumentException::class.java) { OfflinePreferences.validate(json, sizes) }
        }
        val json = sample()
        json.getJSONObject("app").put("a.scanFolders", "unsafe")
        assertThrows(IllegalArgumentException::class.java) { OfflinePreferences.validate(json, sizes) }
        assertThrows(IllegalArgumentException::class.java) {
            OfflinePreferences.validate(sample().put("other", JSONObject()), sizes)
        }
    }

    @Test fun displayHintsKeepTheUnplacedTailAndIgnoreChangedRowsWithoutOpeningFiles() {
        fun book(id: Long) = Book(id, "/absent/$id", "$id.pdf", "$id", "", null, null,
            BookFormat.PDF, 10, 2, 0)
        val books = listOf(book(1), book(2), book(3))
        val hints = listOf(OfflinePreferences.Stamp(2, 10, 1), OfflinePreferences.Stamp(3, 10, 2))
        val result = OfflinePreferences.place(hints, books)
        assertEquals(listOf(book(3), book(1), book(2)), result)
        assertEquals(result, OfflinePreferences.place(hints, result))
        assertEquals(books, OfflinePreferences.place(emptyList(), books))
    }
}
