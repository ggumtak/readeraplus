package com.ggumtak.readeraplus.data

import android.content.Context
import com.ggumtak.readeraplus.render.FontCatalog
import com.ggumtak.readeraplus.settings.AppSettings
import com.ggumtak.readeraplus.settings.LibrarySort
import com.ggumtak.readeraplus.settings.ReaderSettings
import com.ggumtak.readeraplus.settings.Settings
import com.ggumtak.readeraplus.settings.UserStyle
import com.ggumtak.readeraplus.settings.UserStyles
import com.ggumtak.readeraplus.sync.ReadingSync
import com.ggumtak.readeraplus.sync.hex
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** A typed subset of the backup settings. Never read raw preferences into the transfer. */
internal object OfflinePreferences {
    private const val ORDER = "manualOrder"
    private val appKeys = setOf(
        "a.readMode", "a.scrollStyle", "a.highlightLook", "a.swipeToTurn", "a.verticalSwipe",
        "a.longPressSelect", "a.longPressMs", "a.bookmarkByTouch", "a.fullscreen", "a.autoTurnSeconds",
        "a.ttsRate", "a.ttsPitch", "a.ttsSleepMinutes", "a.ttsSleepChapters", "a.ttsHighlight",
        "a.libraryListMode", "a.librarySort",
    )

    // User fonts are separately installed files. Don't send their names or resolve imported paths.
    private fun font(id: String): String = when (id) {
        FontCatalog.SYSTEM_SERIF, FontCatalog.SYSTEM_SANS -> id
        else -> FontCatalog.BUNDLED.firstOrNull { it.id == id }?.id ?: FontCatalog.DEFAULT_ID
    }

    /** [hashes] contains verified eligible books in the SQL order used for the unplaced tail. */
    fun export(c: Context, hashes: Set<String>): JSONObject {
        val owner = ReadingSync.owner(c)
        val app = Settings.app
        val order = linkedSetOf<String>()
        ReadingSync.order(c).keys().filterTo(order) { it in hashes }
        local(c, owner).keys.filterTo(order) { it in hashes }
        if (app.librarySort == LibrarySort.MANUAL) order.addAll(hashes)
        check(ReadingSync.owner(c) == owner)
        return encode(Settings.reader, app, Settings.userStyles, order)
    }

    internal fun encode(
        reader: ReaderSettings, app: AppSettings, styles: List<UserStyle>, order: Set<String>,
    ): JSONObject {
        val values = SettingsJson.appToJson(app)
        return JSONObject()
            .put("reader", SettingsJson.readerToJson(reader.copy(fontId = font(reader.fontId))))
            .put("app", JSONObject().apply { for (key in appKeys) put(key, values.get(key)) })
            .put(SettingsJson.USER_STYLES, UserStyles.toJson(styles.map { it.copy(fontId = font(it.fontId)) }))
            .put(ORDER, JSONArray(order))
    }

    fun validate(settings: JSONObject, sizes: Map<String, Long>) {
        require(settings.keys().asSequence().all { it in setOf("reader", "app", SettingsJson.USER_STYLES, ORDER, "folders") })
        val order = settings.getJSONArray(ORDER)
        require(order.length() <= sizes.size)
        val seen = hashSetOf<String>()
        for (i in 0 until order.length()) {
            val hash = order.getString(i)
            require(hash in sizes && seen.add(hash))
        }
        val app = settings.getJSONObject("app")
        require(app.keys().asSequence().toSet() == appKeys)
        val sort = LibrarySort.valueOf(app.getString("a.librarySort"))
        if (sort == LibrarySort.MANUAL) require(seen.size == sizes.size)
        val reader = settings.getJSONObject("reader")
        require(reader.keys().asSequence().toSet() == SettingsJson.readerToJson(ReaderSettings()).keys().asSequence().toSet())
        require(reader.getString("r.fontId") == font(reader.getString("r.fontId")))
        val styles = settings.getJSONArray(SettingsJson.USER_STYLES)
        require(styles.length() <= UserStyles.MAX)
        val parsed = UserStyles.fromJson(styles)
        require(parsed.size == styles.length() && parsed.all { it.fontId == font(it.fontId) })
    }

    /** Run after the verified rows commit. No credential store, cloud API or pending move is touched. */
    @Synchronized
    fun restore(
        c: Context, settings: JSONObject, sizes: Map<String, Long>, applySettings: Boolean,
        emptyLibrary: Boolean, rowIds: Map<String, Long>, owner: String?,
    ) {
        validate(settings, sizes)
        check(ReadingSync.owner(c) == owner)
        val order = settings.getJSONArray(ORDER)
        if (order.length() > 0) {
            val stamps = Library.db().queryList("SELECT id, size, mtime FROM books", null) {
                Stamp(it.getLong(0), it.getLong(1), it.getLong(2))
            }.associateBy { it.id }
            val incoming = linkedMapOf<String, Stamp>()
            for (i in 0 until order.length()) {
                val hash = order.getString(i)
                val row = stamps.getValue(rowIds.getValue(hash))
                check(row.size == sizes.getValue(hash))
                incoming[hash] = row
            }
            val merged = local(c, owner).toMutableMap()
            val changed = incoming.entries.associate { it.value.id to it.key }
            // Preserve existing positions on every retry, refreshing only their local display hints.
            merged.entries.removeAll { (hash, stamp) ->
                stamp.id !in stamps || (stamp.id in changed && changed[stamp.id] != hash)
            }
            merged.putAll(incoming)
            val json = JSONArray()
            for ((hash, row) in merged) json.put(JSONArray().put(hash).put(row.id).put(row.size).put(row.mtime))
            check(ReadingSync.owner(c) == owner)
            check(store(c).edit().putString(key(owner), json.toString()).commit())
        }
        check(ReadingSync.owner(c) == owner)
        val current = Settings.app
        val app = SettingsJson.appFromJson(settings.getJSONObject("app"), current)
        if (applySettings) {
            Settings.saveReader(SettingsJson.readerFromJson(settings.getJSONObject("reader"), Settings.reader))
            val styles = SettingsJson.userStylesFromJson(settings).orEmpty()
            Settings.saveUserStyles((Settings.userStyles + styles).distinctBy { it.name }.take(UserStyles.MAX))
        }
        // Selecting MANUAL can trigger an account refresh. Never enable that as a side effect.
        val sort = if (owner == null && (emptyLibrary || applySettings)) app.librarySort else current.librarySort
        val next = (if (applySettings) app else current).copy(librarySort = sort)
        if (next != current) Settings.saveApp(next)
        if (applySettings || next != current) check(Settings.raw().edit().commit())
    }

    // A private display hint for already matched rows. Never accepted as proof of file identity,
    // written to the sync queue or included as a row ID in an export. Only manual sort reads it.
    internal data class Stamp(val id: Long, val size: Long, val mtime: Long)
    private fun store(c: Context) = c.getSharedPreferences("offline_order", Context.MODE_PRIVATE)
    private fun key(owner: String?) = if (owner == null) "guest" else
        MessageDigest.getInstance("SHA-256").digest(owner.toByteArray()).hex()
    @Volatile private var cached: Pair<String, Map<String, Stamp>>? = null

    private fun local(c: Context, owner: String?): Map<String, Stamp> {
        val raw = store(c).getString(key(owner), null) ?: return emptyMap()
        cached?.let { if (it.first == raw) return it.second }
        val result = linkedMapOf<String, Stamp>()
        val rows = JSONArray(raw)
        for (i in 0 until rows.length()) {
            val r = rows.getJSONArray(i)
            result[r.getString(0)] = Stamp(r.getLong(1), r.getLong(2), r.getLong(3))
        }
        cached = raw to result
        return result
    }

    fun displayTail(c: Context, owner: String?, books: List<Book>): List<Book> {
        val tail = place(local(c, owner).values, books)
        check(ReadingSync.owner(c) == owner)
        return tail
    }

    internal fun place(order: Collection<Stamp>, books: List<Book>): List<Book> {
        if (order.isEmpty() || books.size < 2) return books
        val remaining = books.associateByTo(LinkedHashMap()) { it.id }
        return buildList(books.size) {
            for (row in order) {
                val book = remaining[row.id] ?: continue
                if (row.size == book.sizeBytes && row.mtime == book.modifiedAt) {
                    add(book)
                    remaining.remove(row.id)
                }
            }
            addAll(remaining.values)
        }
    }
}
