package com.ggumtak.readeraplus.ui.settings

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import com.ggumtak.readeraplus.R
import com.ggumtak.readeraplus.reader.extras.FontChooser
import com.ggumtak.readeraplus.render.FontCatalog
import com.ggumtak.readeraplus.render.FontGroups
import com.ggumtak.readeraplus.render.FontInfo
import com.ggumtak.readeraplus.render.FontManager
import com.ggumtak.readeraplus.render.FontSource
import com.ggumtak.readeraplus.settings.ReaderSettings
import com.ggumtak.readeraplus.settings.Settings
import com.ggumtak.readeraplus.ui.kit.Ink
import com.ggumtak.readeraplus.ui.kit.confirm
import com.ggumtak.readeraplus.ui.kit.dp
import com.ggumtak.readeraplus.ui.kit.horizontal
import com.ggumtak.readeraplus.ui.kit.icon
import com.ggumtak.readeraplus.ui.kit.iconButton
import com.ggumtak.readeraplus.ui.kit.label
import com.ggumtak.readeraplus.ui.kit.lp
import com.ggumtak.readeraplus.ui.kit.pressableBackground
import com.ggumtak.readeraplus.ui.kit.row
import com.ggumtak.readeraplus.ui.kit.toast
import com.ggumtak.readeraplus.ui.kit.vertical
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * "글꼴 관리": the fonts in their [FontGroups] groups (웹소설 추천, 일반 글꼴, 내 글꼴; every font with a sample in
 * its own face; tap = use for reading, delete the fonts added to the app) and 글꼴 추가 (import .ttf/.otf/.ttc via SAF,
 * read the Fonts folder of the internal storage again).
 */
internal class FontsPage(a: SettingsActivity) : SettingsPage(a, SettingsActivity.PAGE_FONTS, "글꼴 관리") {
    private lateinit var body: LinearLayout
    private lateinit var addRow: View
    private var rescanRow: View? = null
    private var loadGen = 0
    private var destroyed = false

    override fun onDestroy() {
        destroyed = true
    }

    override fun build(): View {
        body = ctx.pageBody()
        addRow = ctx.row("글꼴 파일 추가", "TTF · OTF · TTC · 여러 개 선택 가능", ctx.icon(R.drawable.ic_add, 24)) {
            pickFonts()
        }
        rescanRow = ctx.row("Fonts 폴더 다시 읽기", rescanSummary(), ctx.icon(R.drawable.ic_refresh, 24)) {
            rescan()
        }
        load()
        return ctx.pageScroll(body)
    }

    /**
     * Rebuilds the whole page: [fonts] adds the font groups (each header through [section]), then 글꼴 추가 under its
     * own header with the same two row views. All of it lives in [body] because [section] only draws its gap and rule
     * after an earlier header of the same container: a separate font box would cost 글꼴 추가 its line, and rebuilding
     * from scratch keeps a reload from stacking headers.
     */
    private fun rebuild(fonts: (LinearLayout) -> Unit) {
        body.removeAllViews()
        rows.clear()
        missingNote = null
        fonts(body)
        body.section("글꼴 추가")
        body.addView(addRow)
        rescanRow?.let(body::addView)
    }

    /** While the list is loading (or could not be read): one header over a note, so 글꼴 추가 keeps its place and line. */
    private fun showNote(text: String) = rebuild { b ->
        b.section("읽기 글꼴")
        b.addView(ctx.note(text))
    }

    /** The Fonts folder is read in place, which needs all-files access. */
    private fun rescanSummary(): String =
        if (StorageAccess.granted(ctx)) "내부 저장소/Fonts · 복사 없이 바로 사용" else "모든 파일 접근을 허용해야 읽을 수 있습니다"

    override fun onResume() {
        rescanRow?.setSummary(rescanSummary())
    }

    override fun onShown() {
        rescanRow?.setSummary(rescanSummary())
        // The reading font may have changed in the reader popup meanwhile.
        val shown = shownFontId
        val current = Settings.reader.fontId
        if (shown != null && shown != current) {
            if (rows.containsKey(current)) markSelected(current) else load()
        }
    }

    private var shownFontId: String? = null

    /** Views of one font row, kept so selection and late-loaded typefaces update in place. */
    private class RowViews(val title: TextView, val sample: TextView, val check: View)

    private val rows = LinkedHashMap<String, RowViews>()
    private var missingNote: View? = null

    /**
     * Lists the fonts, then loads their typefaces off the main thread. Faces that load within a short budget are
     * shown with the first draw; the rest are applied in a few batches (each batch = one e-ink update) so a big
     * /sdcard/Fonts folder never blocks the list.
     */
    private fun load() {
        val gen = ++loadGen
        showNote("불러오는 중…")
        activity.scope.launch {
            val fonts = withContext(Dispatchers.IO) { runCatching { FontManager.fonts() }.getOrDefault(emptyList()) }
            if (destroyed || gen != loadGen) return@launch
            val first = HashMap<String, Typeface>()
            var next = withContext(Dispatchers.IO) { loadFaces(fonts, 0, first, FIRST_BUDGET_MS) }
            if (destroyed || gen != loadGen) return@launch
            fill(fonts, first)
            while (next < fonts.size) {
                val batch = HashMap<String, Typeface>()
                next = withContext(Dispatchers.IO) { loadFaces(fonts, next, batch, BATCH_BUDGET_MS) }
                if (destroyed || gen != loadGen) return@launch
                for ((id, face) in batch) rows[id]?.let { it.title.typeface = face; it.sample.typeface = face }
            }
        }
    }

    /** Loads typefaces from [from] until [budgetMs] has passed; returns the index of the next font (blocking). */
    private fun loadFaces(fonts: List<FontInfo>, from: Int, out: MutableMap<String, Typeface>, budgetMs: Long): Int {
        val start = SystemClock.uptimeMillis()
        var i = from
        while (i < fonts.size) {
            val f = fonts[i++]
            runCatching { FontManager.typeface(f.id) }.getOrNull()?.let { out[f.id] = it }
            if (SystemClock.uptimeMillis() - start >= budgetMs) break
        }
        return i
    }

    private fun fill(fonts: List<FontInfo>, faces: Map<String, Typeface>) {
        val current = Settings.reader.fontId
        shownFontId = current
        if (fonts.isEmpty()) {
            showNote("글꼴 목록을 읽지 못했습니다.")
            return
        }
        val userDir = File(activity.filesDir, "fonts").absolutePath
        rebuild { b ->
            for (s in FontGroups.sections(fonts) { it }) {
                b.section(s.group.label)
                for (f in s.items) b.addView(fontRow(f, faces[f.id], f.id == current, f.path.startsWith("$userDir/")))
            }
            if (fonts.none { it.id == current }) {
                val fallback = fonts.firstOrNull { it.id == FontCatalog.DEFAULT_ID }?.name ?: "나눔명조"
                missingNote = ctx.note("사용하던 글꼴을 찾을 수 없어 기본 글꼴($fallback)로 읽습니다.").also(b::addView)
            }
        }
    }

    /** The row's third line: where the font comes from. */
    private fun sourceLabel(f: FontInfo, deletable: Boolean): String = when (f.source) {
        FontSource.BUNDLED -> "기본 제공"
        FontSource.SYSTEM -> "시스템"
        FontSource.USER -> if (deletable) "내 글꼴 · 앱에 추가" else "내 글꼴 · Fonts 폴더"
    }

    private fun fontRow(f: FontInfo, face: Typeface?, selected: Boolean, deletable: Boolean): View {
        val r = ctx.horizontal {
            minimumHeight = ctx.dp(72)
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(8), ctx.dp(10))
            background = pressableBackground()
            setOnClickListener { select(f) }
            if (deletable) setOnLongClickListener { delete(f); true }
        }
        val texts = ctx.vertical()
        val title = ctx.label(f.name, 19f, maxLines = 1).apply { face?.let { typeface = it } }
        texts.addView(title)
        val sample = ctx.label(FontChooser.SAMPLE, 16f, maxLines = 1).apply {
            face?.let { typeface = it }
            setPadding(0, ctx.dp(4), 0, 0)
        }
        texts.addView(sample)
        texts.addView(ctx.label(sourceLabel(f, deletable), 14f, color = Ink.GRAY).apply {
            setPadding(0, ctx.dp(4), 0, 0)
        })
        r.addView(texts, lp(0, WRAP_CONTENT, 1f))
        // Always laid out (INVISIBLE when not selected) so moving the check mark never shifts the rows.
        val check = ctx.icon(R.drawable.ic_check, 26).apply {
            contentDescription = "사용 중"
            visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
        r.addView(check)
        if (deletable) {
            r.addView(ctx.iconButton(R.drawable.ic_delete, "글꼴 삭제") { delete(f) })
        }
        rows[f.id] = RowViews(title, sample, check)
        return r
    }

    /** Moves the check mark without rebuilding the list (keeps the scroll position; one small e-ink update). */
    private fun markSelected(id: String) {
        shownFontId = id
        for ((rid, v) in rows) v.check.visibility = if (rid == id) View.VISIBLE else View.INVISIBLE
        if (rows.containsKey(id)) missingNote?.let { body.removeView(it); missingNote = null }
    }

    /** The moved check mark is the feedback (no toast). */
    private fun select(f: FontInfo) {
        if (Settings.reader.fontId == f.id) return
        editReader { it.copy(fontId = f.id) }
        if (rows.containsKey(f.id)) markSelected(f.id) else load()
    }

    /** The row leaving the list is the feedback (no toast). */
    private fun delete(f: FontInfo) {
        ctx.confirm("글꼴 삭제", "‘${f.name}’ 글꼴을 삭제할까요?", ok = "삭제") {
            activity.scope.launch {
                val ok = withContext(Dispatchers.IO) { runCatching { FontManager.deleteUserFont(f.id) }.isSuccess }
                if (destroyed) return@launch
                if (!ok) {
                    ctx.toast("삭제하지 못했습니다")
                    return@launch
                }
                if (Settings.reader.fontId == f.id) editReader { it.copy(fontId = DEFAULT_FONT) }
                load()
            }
        }
    }

    private fun rescan() {
        val appCtx = activity.applicationContext
        activity.scope.launch {
            withContext(Dispatchers.IO) { runCatching { FontManager.refresh(appCtx) } }
            if (destroyed) return@launch
            load()
            ctx.toast("글꼴 목록을 새로 읽었습니다")
        }
    }

    private fun pickFonts() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, SettingsActivity.REQ_FONT_IMPORT)
        } catch (_: Exception) {
            ctx.toast("파일 선택 화면을 열 수 없습니다")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != SettingsActivity.REQ_FONT_IMPORT) return false
        if (resultCode != Activity.RESULT_OK || data == null) return true
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let(uris::add)
        } else {
            data.data?.let(uris::add)
        }
        if (uris.isNotEmpty()) import(uris)
        return true
    }

    private fun import(uris: List<Uri>) {
        val appCtx = activity.applicationContext
        showNote("글꼴을 추가하는 중…")
        activity.scope.launch {
            val added = ArrayList<FontInfo>()
            val failed = ArrayList<String>()
            withContext(Dispatchers.IO) {
                for (u in uris) {
                    runCatching { FontManager.importFont(appCtx, u) }
                        .onSuccess { added += it }
                        .onFailure { e ->
                            val name = u.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: u.toString()
                            failed += "$name (${ErrorLines.reason(e) ?: "글꼴 파일이 아닙니다"})"
                        }
                }
            }
            if (destroyed) return@launch
            load()
            if (failed.isNotEmpty()) {
                ctx.toast("추가하지 못한 파일 ${failed.size}개: ${failed.first()}")
            }
            if (added.size == 1) {
                val f = added[0]
                ctx.confirm("글꼴 추가됨", "‘${f.name}’ 글꼴로 바꿀까요?", ok = "바꾸기") { select(f) }
            } else if (added.size > 1) {
                ctx.toast("글꼴 ${added.size}개를 추가했습니다")
            }
        }
    }

    companion object {
        /** The reading font of a fresh install ("기본값"; also what deleting the current font falls back to). */
        private val DEFAULT_FONT = ReaderSettings().fontId

        /** Typefaces loaded before the list is first drawn (bundled fonts usually all fit). */
        private const val FIRST_BUDGET_MS = 400L
        /** Later batches: one e-ink update per batch. */
        private const val BATCH_BUDGET_MS = 600L
    }
}
