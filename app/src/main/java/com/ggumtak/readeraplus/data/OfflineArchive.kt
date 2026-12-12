package com.ggumtak.readeraplus.data

import com.ggumtak.readeraplus.format.BookFormat
import com.ggumtak.readeraplus.sync.hex
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * PRLIB v1 (big endian): magic, version, metadata length, SHA-256, UTF-8 BackupJson,
 * each distinct original in first appearance order, end marker, EOF. BackupBook.path
 * is a SHA-256, never a filesystem path. No zip extraction, seek or per-file allocation.
 */
internal object OfflineArchive {
    private val magic = "PRLIB\n".toByteArray()
    private const val END = 0x454E4421
    private const val MAX_METADATA = 16 * 1024 * 1024
    private const val MAX_ROWS = 20_000
    private const val INVALID = "이전 파일이 잘못됐거나 손상되었습니다. 원본 기기에서 다시 내보내세요."
    private val hash = Regex("[0-9a-f]{64}")

    fun length(header: ByteArray, sizes: Collection<Long>): Long =
        sizes.fold((magic.size + 4 + 4 + 32 + header.size + 4).toLong(), Math::addExact)

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun encode(data: BackupData, active: () -> Boolean): ByteArray {
        check(data.books.size <= MAX_ROWS && data.books.all {
            it.lookups.size <= BackupJson.MAX_LOOKUPS && it.readingLog.size <= BackupJson.MAX_LOG_DAYS
        }) { "책 또는 기록이 이전 파일의 한도를 넘었습니다. 원본 기기의 기록은 유지됩니다." }
        val bytes = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                check(len <= MAX_METADATA - count) { "기록이 16MiB를 초과합니다. 기존 JSON 백업도 확인하세요." }
                super.write(b, off, len)
            }
        }
        BackupJson.write(data, bytes.bufferedWriter(), pdfNotesBudget = Int.MAX_VALUE) { check(active()) }
        return bytes.toByteArray()
    }

    fun writeHeader(out: OutputStream, header: ByteArray) = with(DataOutputStream(out)) {
        write(magic)
        writeInt(OfflineTransfer.VERSION)
        writeInt(header.size)
        write(sha(header))
        write(header)
    }

    fun finish(out: OutputStream) {
        DataOutputStream(out).writeInt(END)
        out.flush()
    }

    fun verifyEnd(input: InputStream) {
        require(DataInputStream(input).readInt() == END && input.read() == -1) { INVALID }
    }

    class Header(val data: BackupData, val digest: String, val length: Int) {
        val unique = data.books.distinctBy { it.path }
        val sizes = unique.associate { it.path to it.size }
        val folders = checkNotNull(data.settings).getJSONObject("folders")
    }

    fun readHeader(input: InputStream, active: () -> Boolean): Header {
        val stream = DataInputStream(input)
        require(ByteArray(magic.size).also(stream::readFully).contentEquals(magic)) {
            "PureReader 이전 파일(.prlib)을 선택하세요. JSON 백업은 ‘파일에서 복원’을 이용하세요."
        }
        require(stream.readInt() == OfflineTransfer.VERSION) { "이 버전의 이전 파일을 지원하지 않습니다." }
        val n = stream.readInt()
        require(n in 1..MAX_METADATA) { INVALID }
        val digest = ByteArray(32).also(stream::readFully)
        val bytes = ByteArray(n)
        for (i in 0 until n step 65536) {
            check(active())
            stream.readFully(bytes, i, minOf(n - i, 65536))
        }
        require(sha(bytes).contentEquals(digest)) { INVALID }
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val root = try {
            JSONObject(text)
        } catch (e: StackOverflowError) {
            throw IllegalArgumentException(INVALID, e)
        }
        require(root.getString("format") == BackupJson.FORMAT &&
            root.getInt("version") == BackupJson.VERSION && !root.has("origin")) { INVALID }
        val books = root.getJSONArray("books")
        require(books.length() in 1..MAX_ROWS) { INVALID }
        val data = BackupJson.parseObject(root)
        require(data.books.size == books.length() && data.settings != null) { INVALID }
        val types = HashMap<String, Pair<Long, String>>()
        for ((i, book) in data.books.withIndex()) {
            check(active())
            require(hash.matches(book.path) && book.size in 1..Int.MAX_VALUE.toLong() &&
                BookFormat.forFile(book.fileName)?.name == book.format &&
                safeSegment(book.fileName) && !book.trashed && book.missingAt == 0L) { INVALID }
            val type = book.size to book.format
            require(types.getOrPut(book.path) { type } == type) { INVALID }
            val raw = books.getJSONObject(i)
            require(book.bookmarks.size == raw.getJSONArray("bookmarks").length() &&
                book.quotes.size == raw.getJSONArray("quotes").length() &&
                book.lookups.size == (raw.optJSONArray("lookups")?.length() ?: 0) &&
                book.readingLog.size == (raw.optJSONArray("readingLog")?.length() ?: 0)) { INVALID }
            if (raw.has("pdfNotes")) {
                require(book.format == "PDF" && book.pdfNotes != null) { INVALID }
                OfflineMerge.pdfNotes(null, book.pdfNotes)
            }
        }
        val h = Header(data, digest.hex(), n)
        for (key in h.sizes.keys) require(safeSegment(h.folders.getString(key))) { INVALID }
        OfflinePreferences.validate(data.settings, h.sizes)
        return h
    }

    private fun safeSegment(name: String) = name.isNotBlank() && !name.startsWith('.') &&
        name.toByteArray().size <= 220 && name.none { it == '/' || it == '\\' || it.isISOControl() }

    /** Read exactly one raw payload. Even a locally matched book must pass the archive digest. */
    fun transfer(input: InputStream, out: OutputStream?, size: Long, expected: String,
                 buffer: ByteArray, active: () -> Boolean) {
        val digest = MessageDigest.getInstance("SHA-256")
        var left = size
        while (left > 0) {
            check(active())
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            require(n > 0) { INVALID }
            digest.update(buffer, 0, n)
            out?.write(buffer, 0, n)
            left -= n
        }
        check(active())
        require(digest.digest().hex() == expected) { "책 원본의 SHA-256이 다릅니다. 파일을 다시 확인하세요." }
    }
}
