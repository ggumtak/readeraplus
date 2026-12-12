package com.ggumtak.readeraplus

import com.ggumtak.readeraplus.data.*
import com.ggumtak.readeraplus.settings.LibrarySort
import com.ggumtak.readeraplus.settings.Settings
import com.ggumtak.readeraplus.sync.bookHash
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
abstract class OfflineChecks : OfflineFlow() {
    protected fun books() = Library.books(LibraryQuery(), LibrarySort.RECENT)
    protected fun preview(bytes: ByteArray) = OfflineTransfer.preview(c, bytes.inputStream()) { true }
    protected fun restored(plan: OfflineTransfer.Preview, bytes: ByteArray) =
        OfflineTransfer.restore(c, plan, bytes.inputStream(), false) { true }

    protected fun archive(): ByteArray {
        val plan = OfflineTransfer.prepare(c) { true }
        val buffer = ByteArrayOutputStream()
        OfflineTransfer.write(plan, buffer) { true }
        check(buffer.size().toLong() == plan.bytes)
        return buffer.toByteArray()
    }

    protected fun expectRejection(block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        check(failure is IllegalStateException || failure is IllegalArgumentException || failure is IOException) {
            "Expected rejection, got " + failure
        }
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OfflineFailureTest : OfflineChecks() {
    @Test fun damagedTruncatedChangedCancelledAndInterrupted() {
        val root = File(System.getProperty("shots"), "damage").apply { mkdirs() }
        val one = File(root, "one.txt").apply { writeText("first\n".repeat(60000)) }
        val two = File(root, "two.txt").apply { writeText("second\n".repeat(60000)) }
        val source = listOf(one, two).map { checkNotNull(Library.addOrUpdateFile(it)) }
        val bytes = archive()
        // No credential store or real account. Switch the synthetic owner in mid-stream.
        val sync = c.getSharedPreferences("reading_sync", 0)
        val outgoing = OfflineTransfer.prepare(c) { true }
        // A replaced file with the same path, length and timestamp must never leak new bytes
        // into an incomplete external document, even after the user has seen a valid preview.
        val stamp = one.lastModified()
        val original = one.readBytes()
        val replacement = original.clone()
        "PRIVATE_REPLACEMENT".toByteArray().copyInto(replacement, 300000)
        one.writeBytes(replacement)
        check(one.setLastModified(stamp))
        val changed = ByteArrayOutputStream()
        expectRejection { OfflineTransfer.write(outgoing, changed) { true } }
        check("PRIVATE_REPLACEMENT" !in changed.toString("ISO-8859-1"))
        check(changed.size().toLong() < outgoing.bytes - 4)
        one.writeBytes(original)
        check(one.setLastModified(stamp))
        val partial = ByteArrayOutputStream()
        expectRejection {
            OfflineTransfer.write(outgoing, partial) {
                if (partial.size() >= 65536) sync.edit().putString("account", "synthetic").commit()
                true
            }
        }
        check(partial.size() in 65536..131071)
        check(sync.edit().remove("account").commit())
        Library.savePosition(source.first().id, 0, 500, 0.4f, 1000)
        val newer = archive()
        source.forEach { Library.remove(it.id, false) }
        val plan = preview(bytes)
        check(plan.existing == 0 && plan.count == 2 && plan.bytes > one.length() + two.length())
        val staging = File(c.filesDir, "offline-incoming").apply { mkdirs() }
        val interrupted = File(staging, "pr-interrupted.part").apply { writeText("broken") }
        preview(bytes)
        check(!interrupted.exists())
        expectRejection { preview("not a transfer".toByteArray()) }
        expectRejection { preview(bytes.clone().apply { this[9]++ }) }
        expectRejection { preview(bytes.clone().apply { this[12]++ }) }
        expectRejection { preview(bytes.clone().apply { this[48]++ }) }
        expectRejection { restored(plan, newer) }
        expectRejection { restored(plan, bytes.copyOf(bytes.size - 8000)) }
        expectRejection { restored(plan, bytes.clone().apply { this[lastIndex - 20]++ }) }
        expectRejection { restored(plan, bytes + 9.toByte()) }
        var cancelled = false
        expectRejection {
            OfflineTransfer.restore(c, plan, bytes.inputStream(), false) {
                if (staging.listFiles().orEmpty().any { it.length() >= 65536 }) cancelled = true
                !cancelled
            }
        }
        check(cancelled && books().isEmpty() && staging.listFiles()!!.isEmpty())
        val incoming = bytes.inputStream()
        expectRejection {
            OfflineTransfer.restore(c, plan, incoming, true) {
                if (bytes.size - incoming.available() >= 65536) sync.edit().putString("account", "synthetic").commit()
                true
            }
        }
        check(bytes.size - incoming.available() in 65536..131071)
        check(books().isEmpty() && staging.listFiles()!!.isEmpty())
        check(sync.edit().remove("account").commit())
        // Simulate power loss after rename but before SQLite committed the first row.
        val orphan = File(c.filesDir, "offline-books/damage/one.txt")
        one.copyTo(orphan)
        expectRejection { restored(plan, bytes) }
        check(books().isEmpty() && staging.listFiles()!!.isEmpty())
        restored(preview(bytes), bytes)
        check(books().size == 2 && Library.bookByPath(orphan.path) != null)
        check(File(c.filesDir, "offline-books").walk().count { it.isFile } == 2)
        check(books().map { File(it.path).bookHash() }.toSet() == setOf(one.bookHash(), two.bookHash()))
        // A matched original never excuses a broken transfer payload.
        expectRejection { restored(preview(bytes), bytes.clone().apply { this[lastIndex - 80]++ }) }
        check(books().size == 2 && staging.listFiles()!!.isEmpty())
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OfflineConflictTest : OfflineChecks() {
    @Test fun duplicateSourceRenamedDestinationSameNameDifferentBytesAndIndependentEdits() {
        val root = File(System.getProperty("shots"), "conflicts").apply { mkdirs() }
        val original = File(root, "same.txt").apply { writeText("aa\n".repeat(4000)) }
        val first = Library.addOrUpdateFile(original)!!
        val second = Library.addOrUpdateFile(original.copyTo(File(root, "copy.txt"), overwrite = true))!!
        Library.savePosition(first.id, 0, 222, 0.2f, 3000)
        Library.updateBookmarkNote(Library.addBookmark(first.id, 0, 5, "one").id, "phone")
        Library.addQuote(first.id, 0, 10, 15, "first", "phone", 1)
        Library.addQuote(second.id, 0, 10, 15, "first", "alias", 1)
        Library.setReview(first.id, "phone review")
        ReadingLog.add(first.id, 20261112, 120, 5, 700)
        Settings.saveReader(Settings.reader.copy(fontSizeSp = 20f))
        val session = c.getSharedPreferences("reading_sync", 0)
        session.edit().putString("secret", "DO_NOT_COPY").commit()
        val bytes = archive()
        val text = bytes.toString(Charsets.ISO_8859_1)
        check("DO_NOT_COPY" !in text && root.path !in text)
        Library.remove(first.id, false)
        Library.remove(second.id, false)
        val tablet = File(root, "tablet").apply { mkdirs() }
        val different = File(tablet, "same.txt").apply { writeText("bb\n".repeat(4000)) }
        val untouched = Library.addOrUpdateFile(different)!!
        val renamed = original.copyTo(File(tablet, "new.txt"), overwrite = true)
        val target = Library.addOrUpdateFile(renamed)!!
        Settings.saveReader(Settings.reader.copy(fontSizeSp = 18f))
        Library.savePosition(target.id, 0, 111, 0.1f, 1000)
        Library.updateBookmarkNote(Library.addBookmark(target.id, 0, 5, "one").id, "tablet")
        Library.addQuote(target.id, 0, 10, 15, "first", "tablet", 1)
        Library.setReview(target.id, "tablet review")
        val plan = preview(bytes)
        check(plan.count == 1 && plan.existing == 1 && plan.conflicts == 0) {
            "count=" + plan.count + " existing=" + plan.existing + " conflicts=" + plan.conflicts + " titles=" + plan.titles
        }
        // Change the original without changing its length or mtime after consent.
        val stamp = renamed.lastModified()
        renamed.writeText("cc\n".repeat(4000))
        check(renamed.setLastModified(stamp))
        expectRejection { restored(plan, bytes) }
        check(Library.quotes(target.id).size == 1)
        original.copyTo(renamed, overwrite = true)
        check(renamed.setLastModified(stamp - 2000))
        check(preview(bytes).conflicts == 1)
        check(renamed.setLastModified(stamp))
        Library.setTrashed(target.id, true)
        val trashed = preview(bytes)
        check(trashed.conflicts > 0)
        expectRejection { restored(trashed, bytes) }
        check(Library.book(target.id)!!.trashed)
        Library.setTrashed(target.id, false)
        repeat(3) { i ->
            restored(preview(bytes), bytes)
            check(books().size == 2 && Library.book(untouched.id)!!.lastReadAt == 0L)
            check(Library.book(target.id)!!.posOffset == if (i == 0) 111 else 444)
            check(Library.book(target.id)!!.review == "tablet review")
            val notes = Library.bookmarks(target.id)
            check(notes.size == 4 && notes.any { it.offset == 222 } && notes.any { it.note == "phone review" })
            check(notes.filter { it.offset == 5 }.map { it.note }.toSet() == setOf("tablet", "phone"))
            check(Library.quotes(target.id).map { it.note }.sorted() == listOf("alias", "phone", "tablet"))
            check(ReadingLog.summary(20261112, 20261112).seconds == 120L)
            check(Settings.reader.fontSizeSp == 18f && session.getString("secret", null) == "DO_NOT_COPY")
            Library.savePosition(target.id, 0, 444, .4f, 6000)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OfflineLargeTest : OfflineFlow() {
    @Test fun threeLargePdfsWithOneInterruptedRead() {
        val root = File(System.getProperty("shots"))
        val small = File(root, "sample.pdf").readText(Charsets.ISO_8859_1)
        val xref = small.substringAfterLast("startxref").trim().substringBefore("\n").toInt()
        check(small.substring(xref).startsWith("xref"))
        val block = ByteArray(65536) { 'x'.code.toByte() }
        block[0] = '%'.code.toByte()
        block[block.lastIndex] = 10
        val sources = (0..2).map { i ->
            val f = File(root, "big-$i.pdf")
            f.outputStream().use { out ->
                out.write(small.substring(0, xref).toByteArray(Charsets.ISO_8859_1))
                block[1] = ('a'.code + i).toByte()
                repeat(2048) { out.write(block) }
                val tail = small.substring(xref).substringBeforeLast("startxref") +
                    "startxref\n" + (xref + 2048L * block.size) + "\n%%EOF\n"
                out.write(tail.toByteArray(Charsets.ISO_8859_1))
            }
            checkNotNull(Library.addOrUpdateFile(f))
        }
        val plan = OfflineTransfer.prepare(c) { true }
        check(plan.count == 3 && plan.bytes > 384L * 1024 * 1024)
        val archive = File(root, "large.prlib")
        archive.outputStream().use { OfflineTransfer.write(plan, it) { true } }
        check(archive.length() == plan.bytes)
        sources.forEach { Library.remove(it.id, false) }
        val preview = archive.inputStream().use { OfflineTransfer.preview(c, it) { true } }
        check(preview.bytes > archive.length() && preview.free >= preview.bytes)
        val limit = 160L * 1024 * 1024
        var read = 0L
        var maxBlock = 0
        val interrupted = object : FilterInputStream(archive.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (read >= limit) throw IOException("Synthetic USB disconnect")
                maxBlock = maxOf(maxBlock, len)
                return super.read(b, off, len).also { read += it }
            }
        }
        val failure = runCatching { interrupted.use { OfflineTransfer.restore(c, preview, it, false) { true } } }
        check(failure.exceptionOrNull()?.message == "Synthetic USB disconnect" && maxBlock <= 65536)
        check(Library.countBooks(LibraryQuery()) == 0 && File(c.filesDir, "offline-incoming").listFiles()!!.isEmpty())
        archive.inputStream().use { OfflineTransfer.restore(c, preview, it, false) { true } }
        val after = Library.books(LibraryQuery(), LibrarySort.RECENT)
        check(after.size == 3 && after.map { File(it.path).bookHash() }.toSet() == plan.originals.keys)
        val again = archive.inputStream().use { OfflineTransfer.preview(c, it) { true } }
        check(again.existing == 3 && again.bytes < 32L * 1024 * 1024)
        println("Large PDFs: archive=" + plan.bytes + " interruptedAt=" + read + " maxRead=" + maxBlock +
            " heapLimit=" + Runtime.getRuntime().maxMemory() + " required=" + preview.bytes + " retry=" + again.bytes)
    }
}
