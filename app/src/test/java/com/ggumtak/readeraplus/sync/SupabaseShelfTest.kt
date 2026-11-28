package com.ggumtak.readeraplus.sync

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SupabaseShelfTest {
    private val uid = UUID.randomUUID()
    private val bytes = "첫 폰에서 읽던 책".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    private val book = ShelfBook(hash, "읽던 책.txt", bytes.size.toLong())

    private fun runServer(replies: List<ByteArray>, block: (SupabaseShelf, ShelfHttpStub) -> Unit) {
        ShelfHttpStub(replies.map { ShelfReply(200, it) }).use { server ->
            val http = SupabaseHttp(server.origin, "public")
            block(SupabaseShelf(http, uid, { "user" }), server)
            assertTrue(server.requests.all { it.contains("Authorization: Bearer user", true) && it.contains("apikey: public", true) })
        }
    }

    @Test fun uploadListAndFetchValidateTheSameBook() {
        val tmp = File.createTempFile("reader-supabase", ".txt")
        try {
            tmp.writeBytes(bytes)
            runServer(listOf("[]".toByteArray(), "{}".toByteArray(), byteArrayOf(),
                "[${book.json()}]".toByteArray(), "[]".toByteArray(), bytes, ByteArray(bytes.size))) { shelf, server ->
                shelf.upload(book, tmp)
                assertArrayEquals(bytes, server.bodies[1])
                assertTrue(server.requests[1].startsWith("POST /storage/v1/object/readeraplus-books/$uid/$hash "))
                assertEquals(listOf(book), shelf.list())
                assertTrue(server.requests[4].contains("sha256=gt.$hash"))
                shelf.download(book, tmp)
                assertArrayEquals(bytes, tmp.readBytes())
                assertThrows(IllegalArgumentException::class.java) { shelf.download(book, tmp) }
            }
        } finally { tmp.delete() }
    }

    @Test fun staleRevisionIsRejectedAndMissingPositionIsDistinct() {
        val point = SyncRecord(UUID.randomUUID().toString(), SyncPoint(2, 10, .5f, ""))
        runServer(listOf("[]".toByteArray(), "true".toByteArray(), "false".toByteArray())) { shelf, server ->
            assertEquals(null to null, shelf.readProgress("pr1_$hash"))
            assertTrue(shelf.putProgress("pr1_$hash", point, null))
            assertFalse(shelf.putProgress("pr1_$hash", point, point.id))
            assertTrue(JSONObject(server.bodies[1].decodeToString()).isNull("p_expected"))
            assertEquals(point.id, JSONObject(server.bodies[2].decodeToString()).getString("p_expected"))
        }
    }
}
