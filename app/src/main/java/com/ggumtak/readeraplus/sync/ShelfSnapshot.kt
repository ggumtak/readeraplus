package com.ggumtak.readeraplus.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit

/**
 * Display hints only. Reuse a completed hash across nearby list/sort operations only on
 * filesystems exposing both inode and change time. Never authorize an open, placement,
 * upload, progress write or explicit move with this cache.
 */
internal class ShelfSnapshot(private val owner: String?, private val active: () -> Boolean) {
    private data class Stamp(val dev: Long, val inode: Long, val bytes: Long, val mtime: FileTime, val ctime: FileTime)
    private data class Hint(val owner: String?, val stamp: Stamp, val hash: String, val at: Long)

    private companion object {
        val locks = Array(32) { Any() }
        val hints = object : LinkedHashMap<String, Hint>(128, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Hint>?) = size > 2048
        }
        val ttl = TimeUnit.SECONDS.toNanos(60)
    }

    private fun stamp(file: File): Stamp? = try {
        val a = Files.readAttributes(file.toPath(), "unix:dev,ino,size,lastModifiedTime,ctime")
        Stamp((a["dev"] as Number).toLong(), (a["ino"] as Number).toLong(), a["size"] as Long,
            a["lastModifiedTime"] as FileTime, a["ctime"] as FileTime)
    } catch (_: Exception) { null }

    private val priority = PdfPageWork.Yield()
    private val scratch by lazy { ByteArray(64 * 1024) }

    // Private to one fetch. Skip only known *negative* candidates on the post-download
    // race check, never accept a file from either this map or the display cache.
    private val misses = HashMap<String, Stamp>()
    fun matches(path: String, item: ShelfBook): Boolean {
        check(active())
        val file = File(path)
        if (!file.isFile || file.length() != item.size) return false
        val before = stamp(file)
        if (before != null && misses[path] == before) return false
        val actual = try { file.bookHash(active, scratch, priority) } catch (_: IOException) { return false }
        check(active())
        if (before != null) {
            check(before == stamp(file))
            if (actual != item.hash) misses[path] = before
        }
        return actual == item.hash
    }

    fun hash(path: String, size: Long): String? {
        check(active())
        val file = File(path)
        return synchronized(locks[path.hashCode() and 31]) {
            check(active())
            val before = stamp(file)
            if ((before?.bytes ?: file.length()) != size || size <= 0) return@synchronized null
            if (before != null) {
                val hint = synchronized(hints) { hints[path] }
                if (hint != null && hint.owner == owner && hint.stamp == before &&
                    System.nanoTime() - hint.at in 0 until ttl) return@synchronized hint.hash
            }
            val hash = try { file.bookHash(active, scratch, priority) } catch (_: IOException) { return@synchronized null }
            check(active())
            if (before != null) {
                if (before != stamp(file)) return@synchronized null
                synchronized(hints) { hints[path] = Hint(owner, before, hash, System.nanoTime()) }
            }
            hash
        }
    }
}
