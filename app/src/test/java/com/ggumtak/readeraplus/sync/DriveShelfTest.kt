package com.ggumtak.readeraplus.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class DriveShelfTest {
    private val ShelfHttpStub.shelf get() = DriveShelf({ "test-user" }, origin = origin)

    private fun page(vararg files: JSONObject) = JSONObject().put("items", JSONArray(files.toList()))
    private fun file(id: String) = JSONObject().put("id", id).put("createdDate", "2026-01-01T00:00:00Z")
    private val empty = ShelfReply(page())

    @Test fun discoversBooksAcrossPagesAndVerifiesDownloadedContent() {
        val bytes = "다음 폰에서 이어 읽기".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
        val book = ShelfBook(hash, "책.txt", bytes.size.toLong())
        val f = file("bookId").put("title", book.name).put("fileSize", book.size.toString())
            .put("properties", JSONArray().put(JSONObject().put("key", "prKey").put("value", hash)))
        val found = ShelfReply(page(f))
        val tmp = File.createTempFile("drive-test", ".txt")
        try {
            ShelfHttpStub(listOf(ShelfReply(page().put("nextPageToken", "next")), found, found, ShelfReply(200, bytes),
                found, ShelfReply(200, ByteArray(bytes.size)))).use { test ->
                assertEquals(listOf(book), test.shelf.list())
                test.shelf.download(book, tmp)
                assertArrayEquals(bytes, tmp.readBytes())
                assertThrows(IllegalArgumentException::class.java) { test.shelf.download(book, tmp) }
                assertTrue(test.requests[1].contains("pageToken=next"))
                assertTrue(test.requests[3].startsWith("GET /drive/v2/files/bookId?alt=media"))
                assertTrue(test.requests.all { it.contains("Bearer test-user") })
            }
        } finally { tmp.delete() }
    }

    @Test fun sendsBookAndFilenameTogetherAndChecksPositionRevision() {
        val input = File.createTempFile("drive-source", ".txt")
        try {
            input.writeText("동기화 원본")
            val book = ShelfBook(MessageDigest.getInstance("SHA-256").digest(input.readBytes()).hex(), "동기화.txt", input.length())
            val record = SyncRecord(UUID.randomUUID().toString(), SyncPoint(1, 37, .4f, ""))
            val tag = "\"v1\""
            val pos = file("posId").put("etag", tag).put("description", record.encode())
            val revision = ShelfReply(page(pos))
            ShelfHttpStub(listOf(empty, ShelfReply(page(file("folderId"))), ShelfReply(JSONObject().put("fileSize", input.length())),
                revision, revision, ShelfReply(412, byteArrayOf()))).use { test ->
                test.shelf.upload(book, input)
                val sent = test.bodies[2].toString(Charsets.UTF_8)
                for (expected in listOf(book.name, book.hash, "folderId", input.readText())) assertTrue(sent.contains(expected))
                assertEquals(record to tag, test.shelf.readProgress("doc"))
                assertFalse(test.shelf.putProgress("doc", record, tag))
                assertTrue(test.requests.last().contains("If-Match: $tag", ignoreCase = true))
            }
        } finally { input.delete() }
    }
}
