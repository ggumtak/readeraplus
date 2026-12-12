package com.ggumtak.readeraplus.data

import com.ggumtak.readeraplus.format.BookFormat
import com.ggumtak.readeraplus.format.epub.EpubPaths
import com.ggumtak.readeraplus.format.epub.EpubText
import com.ggumtak.readeraplus.format.epub.EpubZip
import com.ggumtak.readeraplus.format.epub.OpfParser
import com.ggumtak.readeraplus.format.txt.TxtCharsets
import com.ggumtak.readeraplus.render.pdftext.ByteSrc
import com.ggumtak.readeraplus.render.pdftext.PdfDoc
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** Local originals and verified staging files only. No URIs, password prompts or remote lookups. */
internal object OfflineSource {
    fun eligible(file: File, format: String): Boolean = try {
        file.isAbsolute && file.isFile && file.length() > 0 && !Files.isSymbolicLink(file.toPath()) &&
            when (format) {
                BookFormat.TXT.name -> text(file)
                BookFormat.PDF.name -> pdf(file)
                BookFormat.EPUB.name -> epub(file)
                else -> false
            }
    } catch (_: Exception) {
        false
    } catch (_: StackOverflowError) {
        false // malformed nested objects
    }

    private fun text(file: File): Boolean {
        val sample = ByteArray(minOf(file.length(), 8192L).toInt())
        RandomAccessFile(file, "r").use { it.readFully(sample) }
        // Check before character-set detection. A ZIP's binary header can look like UTF-16.
        if (sample.size >= 4 && ByteBuffer.wrap(sample).int == 0x504b0304) return false
        val encoding = TxtCharsets.sniff(sample, 0, sample.size)
        val chars = CharArray(sample.size)
        val count = encoding.decoder.decode(sample, encoding.bomLength, sample.size, chars, 0)
        val prefix = String(chars, 0, count)
        return prefix.isNotBlank() && !prefix.startsWith("%PDF-") &&
            prefix.none { it < ' ' && it !in "\t\n\r\u000c" }
    }

    private fun pdf(file: File): Boolean = RandomAccessFile(file, "r").use { input ->
        if (input.length() !in 12..Int.MAX_VALUE.toLong()) return false
        val source = PdfWindow(input)
        if (String(source.copy(0, 5), Charsets.US_ASCII) != "%PDF-") return false
        val tail = minOf(1024, source.size)
        if (!String(source.copy(source.size - tail, tail), Charsets.ISO_8859_1).trimEnd().endsWith("%%EOF")) return false
        // The reader checks /Encrypt on the xref/trailer chain. Never render or extract text here.
        val doc = PdfDoc(source)
        doc.load()
        val pages = doc.trailer?.dict("Root")?.dict("Pages")
        (pages?.int("Count") ?: 0) > 0 && (pages?.arr("Kids")?.size ?: 0) > 0
    }

    /** Avoid mapping a whole large PDF into the app's address space during preflight. */
    private class PdfWindow(private val input: RandomAccessFile) : ByteSrc() {
        override val size = input.length().toInt()
        private val window = ByteArray(minOf(size, 64 * 1024))
        private var base = -window.size
        // Reject badly damaged xrefs instead of letting the reader's recovery scan a giant file.
        private var remaining = 32 * 1024 * 1024

        override fun get(i: Int): Int {
            require(i in 0 until size)
            if (i < base || i - base >= window.size) {
                base = i / window.size * window.size
                input.seek(base.toLong())
                val n = minOf(size - base, window.size)
                require(n <= remaining)
                remaining -= n
                input.readFully(window, 0, n)
            }
            return window[i - base].toInt() and 255
        }

        override fun copy(start: Int, len: Int): ByteArray {
            require(len in 0..minOf(remaining, 8 * 1024 * 1024) && start in 0..size - len)
            remaining -= len
            input.seek(start.toLong())
            return ByteArray(len).also { input.readFully(it) }
        }
    }

    private fun epub(file: File): Boolean {
        if (!boundedDirectory(file)) return false
        // Open strictly. Do not relax Android's ZIP path checks or extract any entry onto disk.
        ZipFile(file).use { zip ->
            val seen = HashSet<String>()
            for (entry in zip.entries()) {
                val name = entry.name
                if (EpubPaths.normalize(name) != name || !seen.add(name)) return false
                // Conservatively exclude even font-only encryption and ZIPs with an APK manifest.
                when (name.lowercase()) {
                    "meta-inf/encryption.xml", "meta-inf/rights.xml", "meta-inf/license.lcpl",
                    "license.lcpl", "androidmanifest.xml", "classes.dex" -> return false
                }
            }
            fun metadata(name: String, limit: Int): String {
                val entry = requireNotNull(zip.getEntry(name))
                require(entry.size in 1..limit.toLong())
                val bytes = zip.getInputStream(entry).use { requireNotNull(EpubZip.readFully(it, entry.size, limit)) }
                require(bytes.size.toLong() == entry.size && CRC32().apply { update(bytes) }.value == entry.crc)
                return EpubText.decode(bytes)
            }
            if (metadata("mimetype", 64).trim() != "application/epub+zip") return false
            val path = OpfParser.rootfile(metadata("META-INF/container.xml", 128 * 1024)) ?: return false
            val pkg = OpfParser.parse(metadata(path, 2 * 1024 * 1024), path) { zip.getEntry(it)?.name }
            return pkg.spine.isNotEmpty() && pkg.spine.size == pkg.spineRefCount &&
                pkg.spine.all { (zip.getEntry(it.path)?.size ?: 0) > 0 }
        }
    }

    /** Bound the ZIP index before ZipFile allocates it. Reject multipart or ZIP64 directories. */
    private fun boundedDirectory(file: File): Boolean = RandomAccessFile(file, "r").use { input ->
        if (input.length() < 22 || input.readInt() != 0x504b0304) return false
        val tail = ByteArray(minOf(input.length(), 65535L + 22).toInt())
        input.seek(input.length() - tail.size)
        input.readFully(tail)
        val buf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        fun short(i: Int) = buf.getShort(i).toInt() and 65535
        for (i in tail.size - 22 downTo 0) {
            if (buf.getInt(i) != 0x06054b50 || short(i + 20) != tail.size - i - 22) continue
            val size = buf.getInt(i + 12)
            val offset = buf.getInt(i + 16).toLong() and 0xffffffffL
            return buf.getInt(i + 4) == 0 && short(i + 8) == short(i + 10) && short(i + 10) in 1..32768 &&
                size in 1..8 * 1024 * 1024 && offset + size == input.length() - tail.size + i
        }
        false
    }
}
