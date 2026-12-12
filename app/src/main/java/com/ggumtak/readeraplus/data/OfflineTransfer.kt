package com.ggumtak.readeraplus.data

import android.content.Context
import com.ggumtak.readeraplus.format.BookFormat
import com.ggumtak.readeraplus.reader.UriPaths
import com.ggumtak.readeraplus.sync.ReadingSync
import com.ggumtak.readeraplus.sync.bookHash
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest

/** Manual transfer only. Nothing is opened by Application, a library query or a background scheduler. */
internal object OfflineTransfer {
    const val VERSION = 1
    private const val CHANGED = "서재나 파일이 변경되었습니다. 다시 확인하세요."
    private const val NO_SPACE = "기기의 여유 공간을 확인하고 같은 파일을 다시 선택하세요."
    private const val PARTS = "offline-incoming"
    private const val LIBRARY = "offline-books"

    // Only the preview holds these checksums (128 KiB per GiB). They never enter the archive.
    private const val BLOCK = 256 * 1024
    internal class Original(val file: File, val size: Long, val title: String, val modified: Long) {
        val checksums = ByteArray((((size - 1) / BLOCK + 1) * 32).toInt())
    }
    class Export internal constructor(
        internal val header: ByteArray, internal val originals: Map<String, Original>,
        val missing: List<String>, val excluded: List<String>, internal val context: Context,
        internal val sameOwner: () -> Boolean,
    ) {
        val count = originals.size
        val titles = originals.values.map { it.title }
        val bytes = OfflineArchive.length(header, originals.values.map { it.size })
    }

    internal data class Match(val id: Long, val file: File, val modified: Long)
    class Preview internal constructor(
        header: OfflineArchive.Header, internal val matches: Map<String, Match>,
        blocked: Set<String>, val free: Long, internal val owner: String?,
    ) {
        internal val digest = header.digest
        val count = header.unique.size
        val conflicts = blocked.size
        val blockedTitles = header.unique.filter { it.path in blocked }.map { it.title.ifBlank { it.fileName } }
        val pdfNotes = header.data.books.count { it.pdfNotes != null }
        val existing = matches.values.count { it.id > 0L }
        val titles = header.unique.map { it.title.ifBlank { it.fileName } }
        val collections = header.data.collections.size
        val bookmarks = header.data.books.sumOf { it.bookmarks.size }
        val quotes = header.data.books.sumOf { it.quotes.size }
        val bytes = requiredSpace(header.sizes.filterKeys { it !in matches }.values, header.length)
    }

    // Room for metadata, SQLite's WAL, PDF sidecars and directory entries on the same private volume.
    internal fun requiredSpace(sizes: Collection<Long>, headerSize: Int): Long =
        sizes.fold(16L * 1024 * 1024 + 3L * headerSize + 4096L * sizes.size, Math::addExact)

    internal fun requireSpace(free: Long, required: Long) {
        check(free >= required && required > 0) { NO_SPACE }
    }

    private fun fileName(file: File, format: String): String {
        val clean = UriPaths.safeFileName(file.name, null, "Book")
        return if (clean.toByteArray().size <= 220 && BookFormat.forFile(clean)?.name == format) clean
        else MetaInfo.truncate(clean.substringBeforeLast('.'), 48) + "." + format.lowercase()
    }

    /** Keep folder groups, not the source filesystem hierarchy. */
    private fun group(folder: File, used: MutableSet<String>): String {
        val label = MetaInfo.truncate(UriPaths.safeFileName(folder.name, null, "Books"), 45)
        var name = label
        var i = 2
        while (!used.add(name)) name = label + " (" + i++ + ")"
        return name
    }

    private fun allowedSource(c: Context, file: File): Boolean {
        val path = file.canonicalFile.toPath()
        if (!path.startsWith(c.applicationInfo.dataDir.let { File(it).canonicalFile.toPath() })) return true
        // Do not let a stale or imported database row name a preference file or other private app data.
        return listOf("books", LIBRARY).any { path.startsWith(File(c.filesDir, it).canonicalFile.toPath()) }
    }

    fun prepare(context: Context, active: () -> Boolean): Export {
        val owner = ReadingSync.owner(context)
        val snapshot = checkNotNull(Backup.snapshot(context, { !active() }, includeSettings = false)).data
        val missing = ArrayList<String>()
        val excluded = ArrayList<String>()
        val originals = linkedMapOf<String, Original>()
        val rows = ArrayList<BackupBook>()
        val byPath = HashMap<String, String>()
        val scratch = ByteArray(BLOCK)
        val digest = MessageDigest.getInstance("SHA-256")
        val folders = JSONObject()
        val groups = HashMap<File, String>()
        val used = HashSet<String>()
        for (book in snapshot.books) {
            check(active())
            val label = book.title.ifBlank { book.fileName }
            if (book.trashed && book.missingAt == 0L) continue
            val file = File(book.path)
            if (book.missingAt > 0 || !file.isAbsolute || !file.isFile || !file.canRead()) {
                missing.add(label)
                continue
            }
            if (file.length() != book.size || file.length() > Int.MAX_VALUE || file.lastModified() != book.mtime ||
                BookFormat.forFile(file.name)?.name != book.format || !allowedSource(context, file) ||
                !OfflineSource.eligible(file, book.format)) {
                excluded.add(label)
                continue
            }
            val original = Original(file, book.size, label, book.mtime)
            var offset = 0
            val hash = try {
                file.bookHash(active, scratch) { n ->
                    check(offset < original.checksums.size) { CHANGED }
                    digest.update(scratch, 0, n)
                    offset += digest.digest(original.checksums, offset, 32)
                }
            } catch (_: IOException) {
                missing.add(label)
                continue
            }
            check(offset == original.checksums.size && file.length() == book.size && file.lastModified() == book.mtime) { CHANGED }
            if (originals.putIfAbsent(hash, original) == null) {
                val parent = checkNotNull(file.parentFile)
                folders.put(hash, groups.getOrPut(parent) { group(parent, used) })
            }
            byPath[book.path] = hash
            rows.add(book.copy(path = hash, fileName = fileName(file, book.format)))
        }
        // MANUAL uses this exact SQL order as the tail after explicit moves.
        val tail = Library.db().queryList("SELECT path FROM books WHERE trashed = 0 ORDER BY title COLLATE NOCASE, id", null) {
            byPath[it.getString(0)]
        }.filterNotNull().toCollection(LinkedHashSet())
        check(tail == originals.keys && owner == ReadingSync.owner(context)) { CHANGED }
        val settings = OfflinePreferences.export(context, tail).put("folders", folders)
        // No raw preferences, backup origin, account, install ID or source path crosses the boundary.
        val data = BackupData(BackupJson.VERSION, System.currentTimeMillis(), rows, snapshot.collections,
            settings, snapshot.txtParseVersion, pdfNotes = { b ->
                val notes = checkNotNull(snapshot.pdfNotes?.invoke(b)) { "PDF 필기를 읽을 수 없거나 크기가 너무 큽니다." }
                OfflineMerge.pdfNotes(null, notes)
                notes
            })
        val bytes = OfflineArchive.encode(data, active)
        check(active() && owner == ReadingSync.owner(context)) { CHANGED }
        val app = context.applicationContext
        return Export(bytes, originals, missing, excluded, app) { ReadingSync.owner(app) == owner }
    }

    fun write(plan: Export, output: OutputStream, active: () -> Boolean) {
        fun valid() = active() && plan.sameOwner()
        fun unchanged(b: Original) = b.file.isFile && b.file.length() == b.size && b.file.lastModified() == b.modified &&
            !Files.isSymbolicLink(b.file.toPath()) && allowedSource(plan.context, b.file)
        check(valid() && plan.count > 0 && plan.originals.values.all { valid() && unchanged(it) }) { CHANGED }
        val buffer = ByteArray(BLOCK)
        val digest = MessageDigest.getInstance("SHA-256")
        val actual = ByteArray(32)
        OfflineArchive.writeHeader(output, plan.header)
        for ((hash, book) in plan.originals) {
            check(valid() && unchanged(book)) { CHANGED }
            var offset = 0
            var written = 0L
            // Refuse a replacement before any of its changed bytes reach the user-selected document.
            val computed = book.file.bookHash(::valid, buffer) { n ->
                digest.update(buffer, 0, n)
                digest.digest(actual, 0, 32)
                check(offset < book.checksums.size && actual.indices.all { actual[it] == book.checksums[offset + it] }) { CHANGED }
                offset += 32
                for (i in 0 until n step 65536) {
                    check(valid()) { CHANGED }
                    output.write(buffer, i, minOf(n - i, 65536))
                }
                written += n
            }
            check(written == book.size && computed == hash) { CHANGED }
        }
        check(valid()) { CHANGED }
        OfflineArchive.finish(output)
    }

    private data class Row(
        val id: Long, val path: String, val trashed: Boolean, val size: Long, val modified: Long, val format: String,
    )
    private fun rows() = Library.db().queryList("SELECT id, path, trashed, size, mtime, format FROM books ORDER BY id", null) {
        Row(it.getLong(0), it.getString(1), it.getInt(2) != 0, it.getLong(3), it.getLong(4), it.getString(5))
    }

    private class Inventory(
        val rows: List<Row>, val matches: Map<String, Match>, val conflicts: Set<String>,
    )

    private fun inventory(c: Context, header: OfflineArchive.Header, active: () -> Boolean): Inventory {
        val rows = rows()
        val matches = HashMap<String, Match>()
        val conflicts = HashSet<String>()
        val lengths = header.sizes.values.toHashSet()
        val formats = header.unique.associate { it.path to it.format }
        val scratch = ByteArray(65536)
        fun inspect(file: File, row: Row?) {
            check(active())
            if (!file.isAbsolute || !file.isFile || file.length() !in lengths ||
                Files.isSymbolicLink(file.toPath()) || !allowedSource(c, file)) return
            val stamp = file.lastModified()
            val hash = file.bookHash(active, scratch)
            if (header.sizes[hash] != file.length()) return
            // Even a correct payload must not attach another edition's stale DB row to this book.
            val stale = row != null && (row.trashed || row.size != file.length() ||
                row.modified != stamp || row.format != formats[hash])
            if (stale || BookFormat.forFile(file.name)?.name != formats[hash] ||
                !OfflineSource.eligible(file, formats.getValue(hash)) ||
                matches.putIfAbsent(hash, Match(row?.id ?: 0L, file, stamp)) != null) conflicts.add(hash)
        }
        for (row in rows) inspect(File(row.path), row)
        // A kill between the final rename and the DB commit leaves a *verified* orphan.
        // Reuse it on retry by content. Never adopt ignored files or search general device storage.
        val reserved = rows.mapTo(HashSet()) { it.path }
        reserved.addAll(Library.db().queryList(LibrarySql.SELECT_IGNORED, null) { it.getString(0) })
        for (dir in File(c.filesDir, LIBRARY).listFiles().orEmpty()) {
            if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) continue
            for (file in dir.listFiles().orEmpty()) {
                if (file.path !in reserved && BookFormat.forFile(file.name) != null) inspect(file, null)
            }
        }
        return Inventory(rows, matches, conflicts)
    }

    @Synchronized
    fun preview(context: Context, input: InputStream, active: () -> Boolean): Preview {
        Library.init(context)
        val owner = ReadingSync.owner(context)
        val header = OfflineArchive.readHeader(input, active)
        val inventory = inventory(context, header, active)
        // Manual recovery only. This directory is never used for complete books.
        File(context.filesDir, PARTS).listFiles().orEmpty().forEach {
            if (it.isFile && it.name.startsWith("pr-") && it.name.endsWith(".part")) it.delete()
        }
        check(active() && owner == ReadingSync.owner(context)) { CHANGED }
        return Preview(header, inventory.matches, inventory.conflicts, context.filesDir.usableSpace, owner)
    }

    @Synchronized
    fun restore(context: Context, plan: Preview, input: InputStream, applySettings: Boolean, active: () -> Boolean) {
        fun valid() = active() && plan.owner == ReadingSync.owner(context)
        check(valid() && plan.conflicts == 0) { CHANGED }
        val header = OfflineArchive.readHeader(input, ::valid)
        require(plan.digest == header.digest) { "미리보기와 다른 파일입니다. 다시 선택하세요." }
        val dir = File(context.filesDir, PARTS)
        check(dir.isDirectory || dir.mkdirs()) { NO_SPACE }
        requireSpace(dir.usableSpace, plan.bytes)
        val staged = LinkedHashMap<String, File>()
        val buffer = ByteArray(65536)
        try {
            for (book in header.unique) {
                check(valid()) { CHANGED }
                if (book.path in plan.matches) {
                    OfflineArchive.transfer(input, null, book.size, book.path, buffer, ::valid)
                } else {
                    requireSpace(dir.usableSpace, requiredSpace(listOf(book.size), header.length))
                    val part = File.createTempFile("pr-", ".part", dir)
                    staged[book.path] = part
                    part.outputStream().use {
                        OfflineArchive.transfer(input, it, book.size, book.path, buffer, ::valid)
                        it.fd.sync()
                    }
                    require(OfflineSource.eligible(part, book.format)) { "지원하지 않거나 보호된 원본입니다." }
                }
            }
            OfflineArchive.verifyEnd(input)
            // The picker, local books and user edits may have changed while the preview was visible.
            val current = inventory(context, header, ::valid)
            check(valid() && current.conflicts.isEmpty() && current.matches == plan.matches) { CHANGED }
            val ids = HashMap<String, Long>()
            val finish = Library.db().inTransaction {
                check(rows() == current.rows && valid()) { CHANGED }
                val reserved = queryList(LibrarySql.SELECT_IGNORED, null) { it.getString(0) }.toHashSet()
                reserved.addAll(current.rows.map { it.path })
                for (b in header.unique) {
                    val match = current.matches[b.path]
                    if (match != null) check(match.file.length() == b.size && match.file.lastModified() == match.modified) { CHANGED }
                    val id = if (match != null && match.id > 0) match.id else {
                        val file = if (match != null) match.file else {
                            val folder = File(File(context.filesDir, LIBRARY), header.folders.getString(b.path))
                            check(folder.isDirectory || folder.mkdirs()) { NO_SPACE }
                            BookCopies.place(staged.getValue(b.path), folder, b.fileName) { it.path in reserved }
                        }
                        check(file.path !in reserved) { CHANGED }
                        insertRow(LibrarySql.INSERT_BOOK, file.path, file.name, file.parent,
                            MetaInfo.clean(b.title, DataLimits.TITLE).ifBlank { MetaInfo.titleFromFileName(file.name) },
                            MetaInfo.clean(b.author, DataLimits.AUTHOR), b.series?.let { MetaInfo.clean(it, 500) },
                            b.seriesIndex, b.format, b.size, file.lastModified(), b.addedAt, b.language?.take(35))
                            .also { check(it > 0) { CHANGED } }
                    }
                    ids[b.path] = id
                }
                val resolved = header.data.books.map { ids.getValue(it.path) to it }
                val postCommit = Backup.mergeOffline(context, header.data, resolved)
                check(valid()) { CHANGED }
                postCommit
            }
            // Past the commit point, complete idempotent sidecars even if the screen just closed.
            finish()
            check(plan.owner == ReadingSync.owner(context)) { CHANGED }
            OfflinePreferences.restore(context, checkNotNull(header.data.settings), header.sizes,
                applySettings, current.rows.isEmpty(), ids, plan.owner)
            InstallState.settleOffer(context)
        } finally {
            staged.values.forEach { it.delete() }
        }
    }
}
