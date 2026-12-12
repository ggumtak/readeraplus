package com.ggumtak.readeraplus.data

import com.ggumtak.readeraplus.settings.AppSettings
import com.ggumtak.readeraplus.settings.ReaderSettings
import com.ggumtak.readeraplus.sync.hex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class OfflineArchiveTest {
    private val payload = "Synthetic book".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(payload).hex()
    private val row = BackupBook(hash, "book.txt", payload.size.toLong(), format = "TXT")

    private fun frame(book: BackupBook, folder: String = "자료"): ByteArray {
        val settings = OfflinePreferences.encode(ReaderSettings(), AppSettings(), emptyList(), setOf(hash))
        settings.put("folders", JSONObject().put(hash, folder))
        val data = BackupData(BackupJson.VERSION, 1, listOf(book, book.copy(title = "alias")), emptyList(), settings)
        val bytes = OfflineArchive.encode(data) { true }
        val out = ByteArrayOutputStream()
        OfflineArchive.writeHeader(out, bytes)
        out.write(payload)
        OfflineArchive.finish(out)
        // The declared size can be deliberately wrong in malformed fixtures.
        assertEquals(OfflineArchive.length(bytes, listOf(payload.size.toLong())), out.size().toLong())
        return out.toByteArray()
    }

    @Test fun singleCopyForTwoRowsAndExactEndOfFile() {
        val archive = frame(row)
        val input = archive.inputStream()
        val header = OfflineArchive.readHeader(input) { true }
        assertEquals(2, header.data.books.size)
        assertEquals(1, header.unique.size)
        assertEquals(setOf(hash), header.sizes.keys)
        val restored = ByteArrayOutputStream()
        OfflineArchive.transfer(input, restored, row.size, hash, ByteArray(5)) { true }
        OfflineArchive.verifyEnd(input)
        assertArrayEquals(payload, restored.toByteArray())
        assertThrows(IllegalArgumentException::class.java) {
            OfflineArchive.transfer(payload.clone().apply { this[0]++ }.inputStream(), null,
                row.size, hash, ByteArray(5)) { true }
        }
    }

    @Test fun rejectUnsafeNamesUnexpectedFormatsAndInvalidSizesEvenWithAValidHeaderChecksum() {
        for (bad in listOf(row.copy(path = "/source/book.txt"), row.copy(fileName = "../x.txt"),
            row.copy(fileName = "x\\y.txt"), row.copy(fileName = "ReaderaPlus-235.apk"),
            row.copy(format = "EPUB"), row.copy(size = 0L), row.copy(trashed = true))) {
            assertThrows(IllegalArgumentException::class.java) {
                OfflineArchive.readHeader(frame(bad).inputStream()) { true }
            }
        }
        for (folder in listOf(".", "..", "../outside", "/private", "a\\b")) {
            assertThrows(IllegalArgumentException::class.java) {
                OfflineArchive.readHeader(frame(row, folder).inputStream()) { true }
            }
        }
    }

    @Test fun reserveSpaceBeyondTwoGiBAndFailClosedOnInsufficientOrUnknownCapacity() {
        val sizes = List(4) { 1L shl 30 }
        val required = OfflineTransfer.requiredSpace(sizes, 65536)
        assertTrue(required > sizes.sum())
        OfflineTransfer.requireSpace(required, required)
        for (free in listOf(0L, -1L, required - 1)) {
            assertThrows(IllegalStateException::class.java) { OfflineTransfer.requireSpace(free, required) }
        }
        assertThrows(ArithmeticException::class.java) { OfflineTransfer.requiredSpace(listOf(Long.MAX_VALUE), 1) }
    }
}
