package com.ggumtak.readeraplus.sync

import android.content.Context
import android.content.SharedPreferences
import com.ggumtak.readeraplus.data.Book
import com.ggumtak.readeraplus.data.Library
import com.ggumtak.readeraplus.data.LibraryQuery
import com.ggumtak.readeraplus.data.OfflinePreferences
import com.ggumtak.readeraplus.settings.LibrarySort
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** The base revision is what the reader actually saw. Never replay an offline edit over a different revision. */
internal enum class Replay { SEND, ACKNOWLEDGE, KEEP_REMOTE }
internal fun replay(base: String, pending: String, remote: String): Replay = when (remote) {
    pending -> Replay.ACKNOWLEDGE
    base -> Replay.SEND
    else -> Replay.KEEP_REMOTE
}

internal object ReadingSync {
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val delayed = mutableMapOf<String, ScheduledFuture<*>>()
    private val sessions = java.util.WeakHashMap<Session, Boolean>()
    private fun prefs(c: Context) = c.getSharedPreferences("reading_sync", Context.MODE_PRIVATE)
    private fun <T> serial(block: () -> T): T = worker.submit(Callable { block() }).get()

    class Session internal constructor(
        internal val document: String, internal val accountId: String, internal var base: String,
        val opening: SyncPoint?, internal var seed: Boolean,
    ) {
        // Only the reader's main thread uses these fields.
        private var section = -1
        private var offset = -1
        fun start(section: Int, offset: Int) { this.section = section; this.offset = offset }
        internal fun moved(point: SyncPoint): Boolean {
            if (section < 0) return false
            if (!seed && section == point.section && offset == point.offset) return false
            seed = false
            start(point.section, point.offset)
            return true
        }
    }

    private fun message(c: Context, text: String) { prefs(c).edit().putString("status", text).apply() }
    fun status(c: Context): String = prefs(c).getString("status", "") ?: ""
    fun user(c: Context): String? = prefs(c).getString("user", null)

    /** Called from an IO dispatcher. Existing credentials and pending edits survive a failed sign-in. */
    fun connect(c: Context, account: SyncAccount, register: Boolean) = serial {
        require(!account.drive)
        if (account.dav) DavShelf(account).connect() else SyncApi(account).login(register)
        AccountVault.read(c) // Never replace an unreadable session.
        saveConnection(c, account)
    }

    /** Verify the foreground grant off the position queue, then serialize only the session change. */
    fun connectDrive(c: Context, user: String, grant: String, active: () -> Boolean) {
        check(active())
        DriveShelf({ grant }, active).connect()
        serial {
            check(active())
            val existing = AccountVault.read(c)
            if (owner(c) != null) {
                check(existing?.drive == true && existing.user == user && owner(c) == existing.device)
                message(c, "Google Drive에 다시 연결했습니다.")
            } else {
                // A process can die after the atomic vault write and before the first prefs commit.
                // Only repair the same verified identity, never adopt another account's pending work.
                check(existing == null || (existing.drive && existing.user == user))
                check(prefs(c).all.keys.all { it == GUEST || it == "orderPending" || it == "driveIssue" || it == "status" })
                check(active())
                val next = existing ?: SyncAccount("https://www.googleapis.com", user, "", UUID.randomUUID().toString(), drive = true)
                check(saveConnection(c, next, writeVault = existing == null))
            }
        }
    }

    private fun saveConnection(c: Context, account: SyncAccount, writeVault: Boolean = true): Boolean {
        if (writeVault) AccountVault.save(c, account)
        invalidate()
        return resetAccount(c).putString("user", account.user).putString("account", account.device).putBoolean("dav", account.dav).putBoolean("drive", account.drive)
            .putString("status", "연결됐습니다. 두 기기에서 같은 책 파일을 여세요.").commit()
    }

    private fun invalidate() {
        delayed.values.forEach { it.cancel(false) }
        delayed.clear()
        parsed = null
        sessions.clear()
    }

    fun disconnect(c: Context) = serial {
        invalidate()
        AccountVault.clear(c)
        resetAccount(c).commit()
    }

    internal fun <T> owned(c: Context, owner: String, block: () -> T): T = serial {
        check(prefs(c).getString("account", null) == owner)
        block()
    }

    // Orders made before sign-in stay local. Never upload them to the next account.
    private const val GUEST = "localOrder.v1"
    private fun resetAccount(c: Context): SharedPreferences.Editor {
        val guest = prefs(c).getString(GUEST, null)
        return prefs(c).edit().clear().putString(GUEST, guest)
    }

    private const val ORDER = "order.v1"
    private fun orderKey(c: Context) = if (owner(c) == null) GUEST else ORDER
    private data class Parsed(val owner: String?, val raw: String, val order: ShelfOrder)
    @Volatile private var parsed: Parsed? = null

    fun order(c: Context): ShelfOrder {
        val account = owner(c)
        val raw = prefs(c).getString(if (account == null) GUEST else ORDER, null) ?: return ShelfOrder()
        parsed?.let { if (it.owner == account && it.raw == raw) return it.order }
        val result = ShelfOrder.decode(raw)
        if (owner(c) == account) parsed = Parsed(account, raw, result)
        return result
    }

    data class Placement(
        val books: List<Book>, val index: Int, val account: String?, val prior: ShelfOrder, val generation: Long,
    )

    fun placement(c: Context, id: Long, account: String?, active: () -> Boolean): Placement {
        val generation = Library.notesGen
        val prior = order(c)
        val books = Library.books(LibraryQuery(), LibrarySort.MANUAL, active)
        val index = books.indexOfFirst { it.id == id }
        check(index >= 0 && active() && generation == Library.notesGen && account == owner(c) && prior == order(c))
        return Placement(books, index, account, prior, generation)
    }

    fun moveTo(c: Context, placement: Placement, target: Int, active: () -> Boolean) {
        val books = placement.books
        require(target in books.indices)
        fun valid() = active() && placement.account == owner(c) && placement.generation == Library.notesGen
        fun identity(b: Book): Pair<String, Long> {
            check(valid())
            val file = File(b.path)
            check(file.length() == b.sizeBytes && file.lastModified() == b.modifiedAt)
            return file.bookHash(::valid) to b.sizeBytes
        }
        val (hash, size) = identity(books[placement.index])
        // Walk backwards only as far as the first known neighbour. New prefix records
        // are committed together with the explicit move, never one at a time.
        val prefix = ArrayList<Pair<String, Long>>()
        for (i in target - 1 downTo 0) {
            val pair = identity(books[if (i >= placement.index) i + 1 else i])
            prefix.add(pair)
            if (pair.first in placement.prior.moves) break
        }
        val next = placement.prior.insert(hash, size, prefix.asReversed()).encode()
        serial {
            check(valid() && order(c) == placement.prior) { "서재가 변경됐습니다. 순서를 다시 확인하세요." }
            check(prefs(c).edit().putString(orderKey(c), next)
                .putBoolean("orderPending", CloudBooks.supportsFiles(c)).commit())
        }
    }

    fun moveFirst(c: Context, book: Book, owner: String?) {
        val file = File(book.path)
        val hash = file.bookHash()
        serial {
            val p = prefs(c)
            check(p.getString("account", null) == owner)
            val next = order(c).front(hash, file.length())
            check(p.edit().putString(orderKey(c), next.encode()).putBoolean("orderPending", CloudBooks.supportsFiles(c)).commit())
        }
    }

    fun owner(c: Context) = prefs(c).getString("account", null)

    /** Network work stays off the position queue. Merge again if a move arrived during the request. */
    @Synchronized
    fun refreshOrder(c: Context): Boolean {
        if (!CloudBooks.supportsFiles(c)) return false
        val a = AccountVault.read(c) ?: return false
        val local = owned(c, a.device) { order(c) }
        val remote = FileShelf.open(c, a) { owner(c) == a.device }.syncOrder(local)
        return owned(c, a.device) {
            val now = order(c)
            val merged = now.merge(remote)
            check(prefs(c).edit().putString(ORDER, merged.encode()).putBoolean("orderPending", merged != remote).commit())
            now != merged
        }
    }

    fun orderPending(c: Context) = prefs(c).getBoolean("orderPending", false)

    fun sorted(c: Context, books: List<Book>, active: () -> Boolean = { true }): List<Book> {
        val owner = owner(c)
        val order = order(c)
        if (books.size < 2) return books
        if (order.moves.isEmpty()) return OfflinePreferences.displayTail(c, owner, books)
        val sizes = order.moves.values.mapTo(hashSetOf()) { it.size }
        val p = prefs(c)
        val snapshot = ShelfSnapshot(owner) { active() && p.getString("account", null) == owner }
        // SQL already supplies title order. Bucket only the manually positioned subset.
        val placed = HashMap<String, MutableList<Book>>()
        val tail = ArrayList<Book>()
        for (book in books) {
            val hash = if (book.sizeBytes in sizes) snapshot.hash(book.path, book.sizeBytes) else null
            if (hash != null && hash in order.moves) placed.getOrPut(hash) { ArrayList() }.add(book)
            else tail.add(book)
        }
        check(active() && owner(c) == owner)
        return buildList(books.size) {
            for (key in order.keys()) placed[key]?.let { addAll(it) }
            addAll(OfflinePreferences.displayTail(c, owner, tail))
        }
    }

    /** On the book-opening IO thread. Offline books still open at the local position. */
    fun open(context: Context, book: Book): Session? {
        val c = context.applicationContext
        if (user(c) == null) return null
        return runCatching { serial {
            val account = AccountVault.read(c) ?: return@serial null
            val doc = "pr1_" + File(book.path).bookHash()
            val p = prefs(c)
            if (account.device != p.getString("account", null)) return@serial null
            if (account.supportsBooks) CloudBooks.onOpen(c, book, doc.removePrefix("pr1_"), account.device)
            val result = runCatching { reconcile(c, p, account, doc) }
            val remote = result.getOrNull()
            if (result.isFailure) message(c, "서버에 연결하지 못했습니다. 기기에 저장하고 다음 연결 때 다시 시도합니다.")
            val base = p.getString("base.$doc", "") ?: ""
            Session(doc, account.device, base, remote?.point, remote == null && book.lastReadAt > 0)
                .also { next ->
                    sessions.keys.removeAll { it.document == doc }
                    sessions[next] = true
                }
        } }.getOrNull()
    }

    /** Writes are serialized with opens, not with UI rendering. Persist edits before attempting the network. */
    fun save(context: Context, session: Session, point: SyncPoint, closing: Boolean) {
        val changed = session.moved(point)
        if (!changed && !closing) return
        val c = context.applicationContext
        worker.execute {
            val doc = session.document
            val p = prefs(c)
            if (sessions[session] != true || session.accountId != p.getString("account", null)) return@execute
            if (changed) {
                val record = SyncRecord(UUID.randomUUID().toString(), point)
                val entry = JSONObject().put("base", session.base).put("record", record.encode())
                p.edit().putString("pending.$doc", entry.toString()).commit()
            }
            if (!p.contains("pending.$doc")) return@execute
            delayed.remove(doc)?.cancel(false)
            val task = Runnable {
                delayed.remove(doc)
                if (p.getString("account", null) != session.accountId) return@Runnable
                flush(c, doc)
            }
            if (closing) task.run() else delayed[doc] = worker.schedule(task, 8, TimeUnit.SECONDS)
        }
    }

    fun checkOnReturn(context: Context, session: Session, changed: () -> Unit) {
        val c = context.applicationContext
        worker.execute {
            try {
                val p = prefs(c)
                if (p.getString("account", null) != session.accountId || !sessions.containsKey(session)) return@execute
                val account = AccountVault.read(c) ?: return@execute
                if (account.device != session.accountId) return@execute
                if (p.contains("pending.${session.document}")) flush(c, session.document)
                if (p.contains("pending.${session.document}")) return@execute
                val remote = if (account.supportsBooks) FileShelf.open(c, account).readProgress(session.document).first
                    else SyncApi(account).read(session.document)
                if (remote != null && remote.id != session.base) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post { changed() }
                }
            } catch (_: Exception) {
                // The open reader remains usable offline.
            }
        }
    }

    private fun flush(c: Context, doc: String) {
        val p = prefs(c)
        try {
            val account = AccountVault.read(c) ?: return
            check(account.device == p.getString("account", null))
            reconcile(c, p, account, doc)
        } catch (_: Exception) {
            message(c, "보낼 위치가 기기에 저장됐습니다. 연결 후 다시 시도할 수 있습니다.")
        }
    }

    fun retry(c: Context) = serial {
        val p = prefs(c)
        val docs = p.all.keys.filter { it.startsWith("pending.") }
        if (docs.isEmpty()) {
            val account = AccountVault.read(c) ?: return@serial
            if (account.supportsBooks) FileShelf.open(c, account).list() else SyncApi(account).login(false)
            message(c, "연결됐습니다. 전송 대기 중인 위치가 없습니다.")
        } else {
            for (key in docs) flush(c, key.removePrefix("pending."))
        }
    }

    fun conflicts(c: Context) = prefs(c).all.filterKeys { it.startsWith("conflict.pr1_") }
        .map { (key, raw) -> key.removePrefix("conflict.").substringBefore('.') to SyncRecord.decode(raw as String) }

    fun restore(c: Context, doc: String, record: SyncRecord) = serial {
        val p = prefs(c)
        val a = checkNotNull(AccountVault.read(c))
        check(a.device == owner(c) && !p.contains("pending.$doc"))
        check(SyncRecord.decode(p.getString("conflict.$doc.${record.id}", null)!!) == record)
        val entry = JSONObject().put("base", p.getString("base.$doc", "")).put("record", record.encode())
        check(p.edit().putString("pending.$doc", entry.toString()).commit())
        reconcile(c, p, a, doc)
    }

    private fun reconcile(c: Context, p: SharedPreferences, account: SyncAccount, doc: String): SyncRecord? {
        val api = SyncApi(account)
        val shelf = if (account.supportsBooks) FileShelf.open(c, account) else null
        val (remote, tag) = shelf?.readProgress(doc) ?: (api.read(doc) to null)
        val version = remote?.id.orEmpty()
        val key = "pending.$doc"
        val pending = p.getString(key, null)
        if (pending == null) {
            p.edit().putString("base.$doc", version).apply()
            return remote
        }
        val entry = JSONObject(pending)
        val local = SyncRecord.decode(entry.getString("record"))
        val previousAttempt = p.getString("attempt.$doc", null)
        val baseSeen = if (previousAttempt != null && previousAttempt == version) version else entry.getString("base")
        val decision = replay(baseSeen, local.id, version)
        val accepted = when (decision) {
            Replay.SEND -> {
                p.edit().putString("attempt.$doc", local.id).commit()
                if (shelf == null) api.write(doc, local) else {
                    check(remote == null || tag != null)
                    check(shelf.putProgress(doc, local, tag))
                }
                local
            }
            Replay.ACKNOWLEDGE -> local
            Replay.KEEP_REMOTE -> remote
        }
        // A concurrent edit is recoverable even after the server position has been opened.
        if (decision == Replay.KEEP_REMOTE) {
            check(p.edit().putString("conflict.$doc.${local.id}", local.encode()).commit())
        }
        val base = accepted?.id.orEmpty()
        for (session in sessions.keys.toList()) {
            if (session.document == doc) {
                if (decision == Replay.KEEP_REMOTE) sessions[session] = false else session.base = base
            }
        }
        val status = if (decision == Replay.KEEP_REMOTE) "다른 기기에서도 위치가 바뀌었습니다. 책을 다시 열면 서버 위치에서 이어집니다."
            else "마지막 읽은 위치를 동기화했습니다."
        val edit = p.edit()
        if (decision != Replay.KEEP_REMOTE) {
            edit.remove("conflict.$doc.${local.id}")
        }
        edit.remove(key).remove("attempt.$doc").putString("base.$doc", base).putString("status", status).commit()
        return accepted
    }
}
