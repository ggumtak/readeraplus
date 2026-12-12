package com.ggumtak.readeraplus.data

import com.ggumtak.readeraplus.render.pdftext.TestPdf
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun needsAnActualLocalBookEvenWithAValidLookingName() {
        assertFalse(OfflineSource.eligible(File(tmp.root, "not-here.pdf"), "PDF"))
        assertFalse(OfflineSource.eligible(tmp.root, "EPUB"))
        val file = tmp.newFile("staged.part")
        assertFalse(OfflineSource.eligible(file, "TXT"))
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16)) {
            file.writeText("소설\n두 번째 장", charset)
            assertTrue(OfflineSource.eligible(file, "TXT"))
        }
        assertFalse(OfflineSource.eligible(file, "PDF"))
        assertFalse(OfflineSource.eligible(file, "EPUB"))
        assertFalse(OfflineSource.eligible(file, "APK"))
        val link = File(tmp.root, "link.txt")
        Files.createSymbolicLink(link.toPath(), file.toPath())
        assertFalse(OfflineSource.eligible(link, "TXT"))
    }

    @Test fun pdfUsesExistingTrailerAndXrefChecksWithoutReadingThePageStreams() {
        val file = tmp.newFile("staged.part")
        val pdf = TestPdf.doc("BT (book) Tj ET").putStream(7, "", ByteArray(200_000))
        for (valid in listOf(pdf.classic(), pdf.xrefStream())) {
            file.writeBytes(valid)
            assertTrue(OfflineSource.eligible(file, "PDF"))
            assertFalse(OfflineSource.eligible(file, "TXT"))
            file.writeBytes(valid.copyOf(valid.size - 6))
            assertFalse(OfflineSource.eligible(file, "PDF"))
        }
        file.writeBytes(pdf.classic(trailerExtra = "/Encrypt 9 0 R"))
        assertFalse(OfflineSource.eligible(file, "PDF"))
        file.writeBytes(pdf.xrefStream(trailerExtra = "/Encrypt 9 0 R"))
        assertFalse(OfflineSource.eligible(file, "PDF"))
    }

    @Test fun epubNeedsLocalSpineAndNoRightsOrInstallerEntries() {
        val file = tmp.newFile("staged.part")
        fun book(extra: String? = null, remote: Boolean = false) {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun entry(name: String, text: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
                entry("mimetype", "application/epub+zip")
                entry("META-INF/container.xml", """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
                val href = if (remote) "https://example.invalid/content.xhtml" else "chapter.xhtml"
                entry("book.opf", """<package><manifest><item id="c" href="$href" media-type="application/xhtml+xml"/></manifest>
                    <spine><itemref idref="c"/></spine></package>""")
                entry("chapter.xhtml", "<html><body><p>One</p></body></html>")
                if (extra != null) entry(extra, "fixture")
            }
        }
        book()
        assertTrue(OfflineSource.eligible(file, "EPUB"))
        assertFalse(OfflineSource.eligible(file, "TXT"))
        book(remote = true)
        assertFalse(OfflineSource.eligible(file, "EPUB"))
        for (extra in listOf("META-INF/encryption.xml", "meta-inf/Rights.xml", "META-INF/license.lcpl",
            "AndroidManifest.xml", "classes.dex", "../text")) {
            book(extra)
            assertFalse(extra, OfflineSource.eligible(file, "EPUB"))
        }
    }
}
