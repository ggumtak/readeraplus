package com.ggumtak.readeraplus.sync

import android.content.Context
import com.ggumtak.readeraplus.data.Book
import com.ggumtak.readeraplus.data.BookCopies
import com.ggumtak.readeraplus.data.LanNames
import com.ggumtak.readeraplus.data.Library
import com.ggumtak.readeraplus.ui.library.LibraryImport
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.Executors

/** File transfers use a separate IO lane: opening a book never waits for an upload of another book. */
internal object CloudBooks {
    private val uploads = Executors.newSingleThreadExecutor()
    private fun prefs(c: Context) = c.getSharedPreferences("reading_sync", Context.MODE_PRIVATE)
    fun supportsFiles(c: Context) = prefs(c).getBoolean("dav", false) || usesDrive(c)
    fun usesDrive(c: Context) = prefs(c).getBoolean("drive", false)
    fun enabled(c: Context) = prefs(c).getBoolean("files", false)
    fun setEnabled(c: Context, value: Boolean) = prefs(c).edit().putBoolean("files", value).apply()
    fun status(c: Context): String = prefs(c).getString("fileStatus", "").orEmpty()

    private fun account(c: Context): SyncAccount = checkNotNull(AccountVault.read(c)).also {
        check(it.supportsBooks && it.device == prefs(c).getString("account", null) && enabled(c))
    }

    fun retryUploads(c: Context) {
        val p = prefs(c)
        val edit = p.edit()
        p.all.keys.filter { it.startsWith("uploaded.") }.forEach { edit.remove(it) }
        edit.putString("fileStatus", "원본 책을 다시 열면 저장소를 확인합니다.").apply()
    }

    fun onOpen(c: Context, book: Book, hash: String, owner: String) {
        if (!enabled(c)) return
        val p = prefs(c)
        if (p.getBoolean("uploaded.$hash", false)) return
        uploads.execute {
            if (!enabled(c) || owner != p.getString("account", null) || p.getBoolean("uploaded.$hash", false)) return@execute
            val file = File(book.path)
            try {
                val name = LanNames.sanitize(book.fileName) ?: return@execute
                val account = account(c)
                check(account.device == owner)
                val cloud = FileShelf.open(c, account) { enabled(c) && p.getString("account", null) == owner }
                val item = ShelfBook(hash, name, file.length())
                val snapshot = File.createTempFile("sync-upload-", ".part", c.cacheDir)
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    DigestInputStream(file.inputStream(), digest).use { input ->
                        snapshot.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                    }
                    check(digest.digest().hex() == hash && snapshot.length() == item.size)
                    if (!enabled(c) || p.getString("account", null) != owner) return@execute
                    cloud.upload(item, snapshot)
                } finally { snapshot.delete() }
                ReadingSync.owned(c, owner) {
                    if (enabled(c)) p.edit().putBoolean("uploaded.$hash", true)
                        .putString("fileStatus", "$name · 업로드 완료").apply()
                }
            } catch (_: Exception) {
                runCatching {
                    ReadingSync.owned(c, owner) {
                        if (enabled(c)) p.edit().putString("fileStatus", "책 파일을 보내지 못했습니다. 연결 후 책을 다시 열면 재시도합니다.").apply()
                    }
                }
            }
        }
    }

    data class Entry(val item: ShelfBook, val local: Library.Candidate?, val owner: String)

    fun list(c: Context, active: () -> Boolean = { true }): List<Entry> {
        val a = account(c)
        fun allowed() = active() && enabled(c) && ReadingSync.owner(c) == a.device
        check(allowed())
        val items = FileShelf.open(c, a, ::allowed).list().distinctBy { it.hash }
        val wanted = items.associateBy { it.hash }
        val sizes = items.mapTo(hashSetOf()) { it.size }
        val snapshot = ShelfSnapshot(a.device, ::allowed)
        val found = HashMap<String, Library.Candidate>()
        if (items.isNotEmpty()) for (row in Library.candidates()) {
            check(allowed())
            if (row.size !in sizes) continue
            val hash = snapshot.hash(row.path, row.size) ?: continue
            if (wanted[hash]?.size == row.size) found.putIfAbsent(hash, row)
            if (found.size == items.size) break
        }
        val ranks = ReadingSync.order(c).keys().withIndex().associate { it.value to it.index }
        val result = items.sortedWith(compareBy({ ranks[it.hash] ?: Int.MAX_VALUE }, { it.name }))
            .map { Entry(it, found[it.hash], a.device) }
        check(allowed() && account(c).device == a.device)
        return result
    }

    @Synchronized
    fun fetch(c: Context, entry: Entry, active: () -> Boolean = { true }): Book {
        val item = entry.item
        val a = account(c)
        check(a.device == entry.owner)
        val p = prefs(c)
        fun allowed() = active() && enabled(c) && ReadingSync.owner(c) == a.device
        val dir = LibraryImport.booksDir(c)
        val transfer = ShelfSnapshot(a.device, ::allowed)
        // Display hints only select the first candidate. Always re-hash before reuse.
        fun existing(rows: List<Library.Candidate>): Book? {
            val hint = entry.local?.let { rows.firstOrNull { row -> row.id == it.id } }
            fun verified(row: Library.Candidate): Book? {
                check(allowed())
                if (!transfer.matches(row.path, item)) return null
                val book = Library.book(row.id) ?: return null
                check(allowed())
                return book.takeIf { !it.trashed && it.path == row.path }
            }
            if (hint != null) verified(hint)?.let { return it }
            for (row in rows) if (row !== hint) verified(row)?.let { return it }
            return null
        }
        check(allowed())
        val generation = Library.notesGen
        val candidates = Library.candidates(item.size)
        existing(candidates)?.let { return it }
        val part = File.createTempFile(BookCopies.IMPORT_PREFIX, BookCopies.PART_SUFFIX, dir)
        try {
            val free = dir.usableSpace
            check(free == 0L || item.size <= free - 8L * 1024 * 1024) { "저장 공간이 부족합니다." }
            ShelfIO.run(::allowed) { FileShelf.open(c, a, ::allowed).download(item, part) }
            // Both providers verify the streamed byte count and SHA-256 before returning.
            check(allowed() && part.length() == item.size)
            // A scan/import can finish during the transfer. No second library scan on
            // the common empty, unchanged candidate set.
            if (generation != Library.notesGen || candidates.isNotEmpty()) {
                existing(if (generation != Library.notesGen) Library.candidates(item.size) else candidates)
                    ?.let { return it }
            }
            return ReadingSync.owned(c, a.device) {
                check(allowed())
                // A missing library path may belong to another edition. Reserve it even when
                // the file no longer exists, and bypass name + size move inference on import.
                val file = BookCopies.place(part, dir, item.name) { Library.bookByPath(it.absolutePath) != null }
                val book = checkNotNull(Library.addOrUpdate(file, explicit = true, detectMove = false))
                p.edit().putBoolean("uploaded.${item.hash}", true).apply()
                book
            }
        } finally { part.delete() }
    }
}
