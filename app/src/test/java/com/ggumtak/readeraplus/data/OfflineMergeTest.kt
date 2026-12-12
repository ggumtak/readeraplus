package com.ggumtak.readeraplus.data

import com.ggumtak.readeraplus.reader.pdf.InkStroke
import com.ggumtak.readeraplus.reader.pdf.InkTool
import com.ggumtak.readeraplus.reader.pdf.PdfNotes
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OfflineMergeTest {
    private val entry = BackupBook(
        "", "book.epub", 42, format = "EPUB", posSection = 2, posOffset = 77, lastReadAt = 50,
        progress = .5f, favorite = true, haveRead = true, metaLocked = true, encoding = "UTF-8",
    )

    @Test fun keepLocalPositionAcrossClockSkewAndLeaveTheOtherPlaceReachable() {
        for (time in listOf(1L, 50L, 100L)) {
            val local = BackupMerge.BookState(lastReadAt = time, toRead = true, encoding = "CP949")
            val (book, plan) = OfflineMerge.book(local, entry, 1, 11, .2f, true) { fail() }
            assertFalse(plan.applyPosition)
            assertTrue(plan.toRead && !plan.haveRead && plan.favorite)
            assertEquals(local.encoding, plan.encoding)
            assertFalse(book.metaLocked)
            val mark = book.bookmarks.single()
            assertEquals(entry.posSection, mark.section)
            assertEquals(entry.posOffset, mark.offset)
            assertEquals(entry.progress, mark.frac)
            val existing = Bookmark(1, 1, mark.section, mark.offset, mark.snippet, 1, mark.note)
            assertTrue(OfflineMerge.bookmarks(listOf(existing), book.bookmarks).inserts.isEmpty())
        }
        val (_, first) = OfflineMerge.book(BackupMerge.BookState(), entry, 0, 0, 0f, false) { fail() }
        assertTrue(first.applyPosition && first.haveRead)
        val read = BackupMerge.BookState(lastReadAt = 50)
        val (repeat, again) = OfflineMerge.book(read, entry, 2, 77, .5f, false) { fail() }
        assertFalse(again.applyPosition)
        assertTrue(repeat.bookmarks.isEmpty())
    }

    @Test fun keepTwoDifferentNotesAtOnePointWithoutMultiplyingEither() {
        val mark = BackupBookmark(1, 7, "chapter", "incoming", 5)
        val here = Bookmark(1, 2, 1, 7, "chapter", 6, "here")
        val marks = listOf(mark, mark.copy(createdAt = 9), mark.copy(note = "here"))
        assertEquals(listOf(mark), OfflineMerge.bookmarks(listOf(here), marks).inserts)
        assertTrue(OfflineMerge.bookmarks(listOf(here, here.copy(note = mark.note)), marks).inserts.isEmpty())

        val q = BackupQuote(1, 2, 3, "a", "remote", 8, style = 2)
        val old = Quote(1, 2, 1, 2, 3, "a", "local", 8, style = 2)
        val quotes = listOf(q, q, q.copy(note = "local"))
        assertEquals(listOf(q), OfflineMerge.quotes(listOf(old), quotes).inserts)
        assertTrue(OfflineMerge.quotes(listOf(old, old.copy(note = q.note)), quotes).inserts.isEmpty())

        val lookup = BackupLookup("sample", note = "other")
        val key = BackupMerge.lookupKey("sample", 0, 0, 0)
        val lookups = listOf(lookup, lookup.copy(note = "local"), lookup)
        assertEquals(listOf(lookup to "sample"), OfflineMerge.lookups(listOf(key to "local"), lookups))
        assertTrue(OfflineMerge.lookups(listOf(key to "local", key to lookup.note), lookups).isEmpty())
    }

    @Test fun localReviewAndPreferencesSurviveAnImportWithConflictingValues() {
        val here = BackupMerge.BookState(lastReadAt = 5, review = "local", reviewAt = 15)
        val review = "한".repeat(19_999) + "🌲" + "문".repeat(43_000)
        val other = entry.copy(review = review, reviewAt = 60)
        val (book, plan) = OfflineMerge.book(here, other, 2, 77, .5f, false) { fail() }
        assertEquals(here.review, plan.review)
        assertEquals(here.reviewAt, plan.reviewAt)
        val notes = OfflineMerge.bookmarks(emptyList(), book.bookmarks).inserts
        assertEquals(review, notes.joinToString("") { it.note })
        assertTrue(notes.all { it.note.length <= DataLimits.NOTE && !it.note.last().isHighSurrogate() })
        val prefs = PrefsRow(null, 33, "local", "old return")
        val source = BackupPrefs(null, 40, "other", "new return")
        assertEquals(prefs, OfflineMerge.prefs(prefs, source, plan))
    }

    private fun notes(color: Int, mark: Int, count: Int = 1) = PdfNotes().apply {
        repeat(count) {
            add(3, InkStroke(InkTool.HIGHLIGHTER, color, 2f, floatArrayOf(1f, 2f, 4f, 5f), floatArrayOf(.4f, 1f)))
        }
        toggleBookmark(mark)
    }.toJson()

    @Test fun samePageInkAndAlternatePdfPositionSurviveRetry() {
        val here = BackupMerge.BookState(lastReadAt = 10)
        val pages = ArrayList<Int>()
        OfflineMerge.book(here, entry.copy(format = "PDF"), 1, 0, .1f, false) { pages += it }
        val incoming = notes(42, 7, 2)
        val text = checkNotNull(OfflineMerge.pdfNotes(notes(-10, 1), incoming, pages.single()))
        val merged = PdfNotes.fromJson(text)
        assertArrayEquals(intArrayOf(1, 2, 7), merged.bookmarks())
        assertEquals(listOf(-10, 42, 42), merged.strokes(3).map { it.color })
        assertNull(OfflineMerge.pdfNotes(text, incoming, 2))
    }

    @Test fun corruptSidecarAndFailedWriteKeepPreviousFileAndAllowRetry() {
        val dir = Files.createTempDirectory("transfer").toFile()
        try {
            val old = notes(1, 2)
            val incoming = notes(2, 3)
            val file = PdfNoteFiles.file(dir, 7)
            file.writeText("broken")
            assertThrows(Exception::class.java) { OfflineMerge.writePdfNotes(dir, 7, incoming) }
            assertEquals("broken", file.readText())
            file.writeText(old)
            assertThrows(Exception::class.java) { OfflineMerge.writePdfNotes(dir, 7, "{") }
            assertEquals(old, file.readText())
            val blocked = File(dir, "7.json.transfer.tmp")
            check(blocked.mkdir())
            assertThrows(Exception::class.java) { OfflineMerge.writePdfNotes(dir, 7, incoming) }
            assertEquals(old, file.readText())
            blocked.delete()
            repeat(2) { OfflineMerge.writePdfNotes(dir, 7, incoming) }
            assertEquals(listOf(1, 2), PdfNotes.fromJson(file.readText()).strokes(3).map { it.color })
        } finally {
            dir.deleteRecursively()
        }
    }
}
