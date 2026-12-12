package com.ggumtak.readeraplus.data

import com.ggumtak.readeraplus.reader.pdf.PdfNotesStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Offline imports identify the book by its verified bytes. Device clocks cannot settle independent edits. */
internal object OfflineMerge {
    fun book(
        cur: BackupMerge.BookState, b: BackupBook, section: Int, offset: Int, progress: Float, locked: Boolean,
        savePdfPage: (Int) -> Unit,
    ): Pair<BackupBook, BackupMerge.BookResult> {
        val read = cur.lastReadAt > 0 || section != 0 || offset != 0 || progress > 0
        val incomingRead = b.lastReadAt > 0 || b.posSection != 0 || b.posOffset != 0 || b.progress > 0
        val extra = ArrayList<BackupBookmark>()
        if (read && incomingRead && (section != b.posSection || offset != b.posOffset)) {
            if (b.format == "PDF") {
                savePdfPage(b.posSection)
            } else {
                val label = "다른 기기에서 읽던 위치 · ${(b.progress * 100).toInt()}%"
                extra += BackupBookmark(b.posSection, b.posOffset, label, label, b.lastReadAt, frac = b.progress)
            }
        }
        // A review is a single field. Keep the other version in the notes hub without truncating long text.
        val keepReview = cur.review.isNotEmpty() || cur.reviewAt > 0
        if (keepReview && b.review.isNotBlank() && cur.review != b.review) {
            var i = 0
            var part = 1
            while (i < b.review.length) {
                var end = minOf(b.review.length, i + DataLimits.NOTE)
                if (end < b.review.length && b.review[end - 1].isHighSurrogate()) end--
                extra += BackupBookmark(0, 0, "다른 기기의 리뷰 · ${part++}", b.review.substring(i, end), b.reviewAt)
                i = end
            }
        }
        val incoming = b.copy(
            metaLocked = b.metaLocked && !locked,
            bookmarks = if (extra.isEmpty()) b.bookmarks else b.bookmarks + extra,
        )
        val haveRead = cur.haveRead || (!cur.toRead && b.haveRead)
        val merged = BackupMerge.book(cur, b, fileFound = true).copy(
            applyPosition = !read && incomingRead, deviceNewer = read,
            haveRead = haveRead, toRead = !haveRead && (cur.toRead || b.toRead),
            trashed = cur.trashed, missingAt = cur.missingAt,
            review = if (keepReview) cur.review else b.review,
            reviewAt = if (keepReview) cur.reviewAt else b.reviewAt,
            encoding = if (read || cur.encoding.isNotBlank()) cur.encoding else b.encoding,
        )
        return incoming to merged
    }

    fun prefs(current: PrefsRow?, backup: BackupPrefs?, r: BackupMerge.BookResult): PrefsRow? {
        val fill = BackupJson.mergePrefs(current, backup, r.haveRead, r.deviceNewer) ?: return current
        return if (current == null) fill else PrefsRow(
            current.txtOverride ?: fill.txtOverride, current.finishedAt.takeIf { it > 0 } ?: fill.finishedAt,
            current.episodeLabel ?: fill.episodeLabel, current.returnMark ?: fill.returnMark,
        )
    }

    // Include the text of the edit in the identity. Two notes at the same location must both stay
    // independently editable. Giving the same archive again must not add another copy of either.
    fun bookmarks(existing: List<Bookmark>, incoming: List<BackupBookmark>): BackupMerge.BookmarkPlan {
        fun key(section: Int, offset: Int, snippet: String, note: String) = BackupBookmark(section, offset, snippet, note, 0)
        val seen = existing.mapTo(HashSet()) { key(it.section, it.offset, it.snippet, it.note) }
        val inserts = incoming.filter { seen.add(key(it.section, it.offset, it.snippet, it.note)) }
        return BackupMerge.BookmarkPlan(inserts, emptyList())
    }

    fun quotes(existing: List<Quote>, incoming: List<BackupQuote>): BackupMerge.QuotePlan {
        fun key(section: Int, start: Int, end: Int, text: String, note: String, style: Int) =
            BackupQuote(section, start, end, text, note, 0, style)
        val seen = existing.mapTo(HashSet()) { key(it.section, it.start, it.end, it.text, it.note, it.style) }
        val inserts = incoming.filter { seen.add(key(it.section, it.start, it.end, it.text, it.note, it.style)) }
        return BackupMerge.QuotePlan(inserts, emptyList())
    }

    fun lookups(existing: List<Pair<String, String>>, incoming: List<BackupLookup>): List<Pair<BackupLookup, String>> {
        val seen = existing.toHashSet()
        return incoming.mapNotNull { l ->
            val word = LookupWords.key(l.word)
            if (word.isNotEmpty() && seen.add(BackupMerge.lookupKey(word, l.section, l.start, l.createdAt) to l.note)) {
                l to word
            } else null
        }
    }

    fun pageBookmark(page: Int) = """{"v":1,"bookmarks":[$page],"pages":{}}"""

    private fun integer(value: Any?): Int {
        require(value is Number && value.toDouble() == value.toInt().toDouble())
        return value.toInt()
    }

    private fun validateStroke(stroke: JSONObject) {
        require(integer(stroke.get("t")) in 0..1)
        integer(stroke.get("c"))
        val width = stroke.get("w")
        require(width is Number && width.toFloat().isFinite() && width.toFloat() >= 0f)
        val points = stroke.getJSONArray("p")
        require(points.length() >= 2 && points.length() % 2 == 0)
        for (j in 0 until points.length()) {
            val n = points.get(j)
            require(n is Number && n.toFloat().isFinite())
        }
        if (stroke.has("q")) {
            val pressure = stroke.getJSONArray("q")
            require(pressure.length() == points.length() / 2)
            for (j in 0 until pressure.length()) {
                val n = pressure.get(j)
                require(n is Number && n.toFloat() in 0f..1f)
            }
        }
    }

    /** Union by stroke, preserving the draw order and every existing local stroke, even on shared pages. */
    fun pdfNotes(local: String?, incoming: String?, page: Int? = null): String? {
        val result = if (local == null) JSONObject("""{"v":1,"bookmarks":[],"pages":{}}""") else JSONObject(local)
        val marks = result.getJSONArray("bookmarks")
        val pages = result.getJSONObject("pages")
        val seen = HashSet<Int>()
        var changed = false
        fun mark(p: Int, append: Boolean) {
            require(p >= 0)
            if (seen.add(p) && append) {
                marks.put(p)
                changed = true
            }
        }
        fun add(obj: JSONObject, append: Boolean) {
            require(integer(obj.get("v")) == 1)
            val bookmarks = obj.getJSONArray("bookmarks")
            for (i in 0 until bookmarks.length()) mark(integer(bookmarks.get(i)), append)
            val strokes = obj.getJSONObject("pages")
            for (key in strokes.keys()) {
                require(key.toInt() >= 0 && key.toInt().toString() == key)
                val source = strokes.getJSONArray(key)
                val target = pages.optJSONArray(key) ?: JSONArray()
                // An intentional second pass of a translucent highlighter must survive a round trip.
                val known = HashMap<String, Int>()
                if (append) for (i in 0 until target.length()) {
                    val id = target.getJSONObject(i).toString()
                    known[id] = (known[id] ?: 0) + 1
                }
                for (i in 0 until source.length()) {
                    val stroke = source.getJSONObject(i)
                    validateStroke(stroke)
                    if (!append) continue
                    val id = stroke.toString()
                    val count = known[id] ?: 0
                    if (count > 0) known[id] = count - 1 else {
                        target.put(stroke)
                        changed = true
                    }
                }
                if (append) pages.put(key, target)
            }
        }
        add(result, false)
        if (incoming != null) add(JSONObject(incoming), true)
        if (page != null) mark(page, true)
        if (!changed) return null
        return (if (local == null && incoming != null && page == null) incoming else result.toString()).also {
            require(it.length <= PdfNoteFiles.MAX_BACKUP_BOOK_CHARS)
        }
    }

    /** Serialize with the PDF reader. An unreadable file or failed rename must leave the old file intact. */
    fun writePdfNotes(dir: File, id: Long, text: String) = synchronized(PdfNotesStore) {
        val target = PdfNoteFiles.file(dir, id)
        val local = if (target.exists()) checkNotNull(PdfNoteFiles.readText(dir, id, PdfNoteFiles.MAX_BACKUP_BOOK_CHARS))
            else null
        val merged = pdfNotes(local, text) ?: return@synchronized
        check(dir.isDirectory || dir.mkdirs())
        val tmp = File(dir, "$id.json.transfer.tmp")
        try {
            tmp.outputStream().use { out ->
                out.write(merged.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            check(tmp.renameTo(target)) { "PDF 필기를 저장하지 못했습니다. 파일을 다시 가져와 주세요." }
        } finally {
            tmp.delete()
        }
    }
}
