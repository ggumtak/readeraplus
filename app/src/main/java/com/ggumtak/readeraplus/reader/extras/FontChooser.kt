package com.ggumtak.readeraplus.reader.extras

import android.app.Activity
import android.app.Fragment
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.ggumtak.readeraplus.R
import com.ggumtak.readeraplus.reader.ReaderActivity
import com.ggumtak.readeraplus.reader.ReaderHost
import com.ggumtak.readeraplus.render.FontGroups
import com.ggumtak.readeraplus.render.FontInfo
import com.ggumtak.readeraplus.render.FontManager
import com.ggumtak.readeraplus.render.FontSource
import com.ggumtak.readeraplus.settings.Settings
import com.ggumtak.readeraplus.ui.kit.Ink
import com.ggumtak.readeraplus.ui.kit.alert
import com.ggumtak.readeraplus.ui.kit.dp
import com.ggumtak.readeraplus.ui.kit.groupLinePx
import com.ggumtak.readeraplus.ui.kit.horizontal
import com.ggumtak.readeraplus.ui.kit.icon
import com.ggumtak.readeraplus.ui.kit.label
import com.ggumtak.readeraplus.ui.kit.lp
import com.ggumtak.readeraplus.ui.kit.pressableBackground
import com.ggumtak.readeraplus.ui.kit.showNoAnim
import com.ggumtak.readeraplus.ui.kit.toast
import com.ggumtak.readeraplus.ui.kit.vertical
import com.ggumtak.readeraplus.ui.settings.SettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "글꼴" chooser: every font rendered in its own typeface, plus "글꼴 추가…" (SAF import through
 * [FontImportFragment]) and a shortcut to the font management page. From the reading-settings popup it is a compact
 * drop-down list under the row ([CompactList]); without an anchor, a dialog with a sample line per font. Both list
 * the fonts under the [FontGroups] headers (웹소설 추천, 일반 글꼴, 내 글꼴).
 */
internal object FontChooser {
    /** The sample line under each font's name, here and on 글꼴 관리 (every Hangul shape class, Latin, digits). */
    const val SAMPLE = "다람쥐 헌 쳇바퀴에 타고파 Aa 123"
    @Volatile private var loading = false

    /**
     * Loads the fonts off the main thread, then shows the list: a compact drop-down [widthPx] wide under [anchor]
     * (right edge [rightInsetPx] inside it) while the anchor is on screen, else the dialog.
     */
    fun show(
        activity: Activity,
        currentId: String,
        anchor: View? = null,
        widthPx: Int = 0,
        rightInsetPx: Int = 0,
        onPick: (String) -> Unit,
    ) {
        if (loading) return
        loading = true
        val scope = MainScope()
        PanelRegistry.job(activity, scope.launch {
            // Name tables and typefaces are loaded off the main thread; the dialog opens once, fully drawn.
            val entries = try {
                withContext(Dispatchers.IO) {
                    val fonts = runCatching { FontManager.fonts() }.getOrDefault(emptyList())
                    fonts.map { f -> f to runCatching { FontManager.typeface(f.id) }.getOrNull() }
                }
            } finally {
                // Also when cancelled (ReaderPanels.dismissAll): the chooser must open again next time.
                loading = false
            }
            scope.cancel()
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (anchor != null && widthPx > 0) {
                // The settings popup was closed while loading: nothing to drop down from.
                if (anchor.isAttachedToWindow) showList(activity, anchor, widthPx, rightInsetPx, entries, currentId, onPick)
            } else {
                showDialog(activity, entries, currentId, onPick)
            }
        })
    }

    private fun showList(
        activity: Activity,
        anchor: View,
        widthPx: Int,
        rightInsetPx: Int,
        entries: List<Pair<FontInfo, Typeface?>>,
        currentId: String,
        onPick: (String) -> Unit,
    ) {
        val sections = FontGroups.sections(entries) { it.first }
        val rows = ArrayList<ListEntry>(entries.size + sections.size + 2)
        for (s in sections) {
            rows += ListEntry(s.group.label, header = true) {}
            for ((font, tf) in s.items) {
                val note = sourceNote(font.source)
                rows += ListEntry(font.name, checked = font.id == currentId, typeface = tf, note = note) { onPick(font.id) }
            }
        }
        // The actions stay last, outside the groups (CompactList draws the black line above them).
        rows += ListEntry("글꼴 추가…", action = true) { FontImportFragment.start(activity, onPick) }
        rows += ListEntry("글꼴 관리", action = true) { openFonts(activity) }
        CompactList.show(activity, anchor, rows, widthPx, rightInsetPx)
    }

    /**
     * 글꼴 관리: our own settings page, through the reader when it is one (its device light treats it as ours, U §4.2);
     * inside 설정 (보기 설정 → 글꼴) a page pushed on the same stack, which keeps the reader's book ([OpenBook]).
     */
    private fun openFonts(activity: Activity) {
        when (activity) {
            is ReaderActivity -> activity.openAppSettings(SettingsActivity.PAGE_FONTS)
            is SettingsActivity -> activity.push(SettingsActivity.PAGE_FONTS)
            else -> SettingsActivity.open(activity, SettingsActivity.PAGE_FONTS)
        }
    }

    /** A line of the dialog's list: a group header ([header] set) or a font. */
    private class DialogRow(val header: String?, val font: FontInfo?, val typeface: Typeface?)

    /**
     * The dialog's list flattened: each group's header, then its fonts. Positions in the adapter (taps, the first
     * [android.widget.ListView.setSelection]) are positions in this list, headers included.
     */
    private fun dialogRows(entries: List<Pair<FontInfo, Typeface?>>): List<DialogRow> {
        val sections = FontGroups.sections(entries) { it.first }
        val out = ArrayList<DialogRow>(entries.size + sections.size)
        for (s in sections) {
            out += DialogRow(s.group.label, null, null)
            for ((font, tf) in s.items) out += DialogRow(null, font, tf)
        }
        return out
    }

    private fun showDialog(activity: Activity, entries: List<Pair<FontInfo, Typeface?>>, currentId: String, onPick: (String) -> Unit) {
        val items = dialogRows(entries)
        val adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getViewTypeCount() = 2
            override fun getItemViewType(position: Int) = if (items[position].header != null) TYPE_HEADER else TYPE_FONT
            // Headers can't be tapped; ListView then also leaves out the dividers next to them.
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = items[position].header == null
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = items[position]
                if (item.header != null) {
                    val h = (convertView as? TextView) ?: buildHeader(activity)
                    h.text = item.header
                    setHeaderLine(activity, h, line = position > 0)
                    return h
                }
                val row = (convertView as? LinearLayout) ?: buildRow(activity)
                val font = item.font!!
                val tf = item.typeface
                val name = row.findViewWithTag<TextView>("name")
                val sample = row.findViewWithTag<TextView>("sample")
                val src = row.findViewWithTag<TextView>("src")
                val check = row.findViewWithTag<ImageView>("check")
                name.text = font.name
                name.typeface = tf ?: Typeface.DEFAULT
                sample.text = SAMPLE
                sample.typeface = tf ?: Typeface.DEFAULT
                src.text = sourceNote(font.source).orEmpty()
                val selected = font.id == currentId
                check.setImageResource(if (selected) R.drawable.ic_radio_button_checked else R.drawable.ic_radio_button_unchecked)
                name.paint.isFakeBoldText = selected
                return row
            }
        }
        val dialog = activity.alert()
            .setTitle("글꼴")
            .setAdapter(adapter) { d, which ->
                val font = items.getOrNull(which)?.font ?: return@setAdapter
                d.dismiss()
                onPick(font.id)
            }
            .setNeutralButton("글꼴 추가…") { _, _ -> FontImportFragment.start(activity, onPick) }
            .setPositiveButton("글꼴 관리") { _, _ -> openFonts(activity) }
            .setNegativeButton("닫기", null)
            .showNoAnim()
        PanelRegistry.dialog(activity, dialog)
        dialog.listView?.apply {
            selector = ColorDrawable(Color.TRANSPARENT)
            divider = ColorDrawable(Ink.DISABLED)
            dividerHeight = 1
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = false
            val idx = items.indexOfFirst { it.font?.id == currentId }
            if (idx > 2) setSelection(idx - 2)
        }
    }

    /** A group header of the dialog: 15 sp bold black on the font rows' 20 dp start line, a heading for TalkBack. */
    private fun buildHeader(activity: Activity): TextView = activity.label("", 15f, bold = true, maxLines = 1).apply {
        if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }

    /**
     * Every header but the first gets the black group rule ([groupLinePx]) along its top; set on each bind, since
     * the list reuses header views at other positions.
     */
    private fun setHeaderLine(activity: Activity, h: TextView, line: Boolean) {
        val lineH = if (line) activity.groupLinePx() else 0
        h.background = if (line) {
            LayerDrawable(arrayOf(ColorDrawable(Ink.LINE))).apply {
                setLayerGravity(0, Gravity.TOP or Gravity.FILL_HORIZONTAL)
                setLayerHeight(0, lineH)
            }
        } else {
            null
        }
        h.setPadding(activity.dp(20), activity.dp(12) + lineH, activity.dp(16), activity.dp(6))
    }

    private const val TYPE_FONT = 0
    private const val TYPE_HEADER = 1

    /** Where a font comes from, beside its name: the bundled ones need no note. */
    private fun sourceNote(source: FontSource): String? = when (source) {
        FontSource.BUNDLED -> null
        FontSource.USER -> "내 글꼴"
        FontSource.SYSTEM -> "시스템"
    }

    private fun buildRow(activity: Activity): LinearLayout = activity.horizontal {
        background = pressableBackground()
        minimumHeight = activity.dp(52)
        setPadding(activity.dp(20), activity.dp(6), activity.dp(16), activity.dp(6))
        val texts = activity.vertical()
        val top = activity.horizontal()
        top.addView(activity.label("", 17f, maxLines = 1).apply { tag = "name" }, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(activity.label("", 14f, color = Ink.GRAY).apply { tag = "src"; setPadding(activity.dp(8), 0, 0, 0) })
        texts.addView(top, lp())
        texts.addView(activity.label("", 15f, maxLines = 1).apply { tag = "sample"; setPadding(0, activity.dp(3), 0, 0) })
        addView(texts, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(activity.icon(R.drawable.ic_radio_button_unchecked, 22).apply {
            tag = "check"
            (layoutParams as LinearLayout.LayoutParams).leftMargin = activity.dp(12)
        })
    }

    /** Imports [uri] and reports the new font id (main thread). */
    internal fun importFont(activity: Activity, uri: Uri, onPick: ((String) -> Unit)?) {
        val scope = MainScope()
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { FontManager.importFont(activity.applicationContext, uri) } }
            scope.cancel()
            if (activity.isDestroyed) return@launch
            result.onSuccess { info ->
                activity.toast("‘${info.name}’ 글꼴을 추가했습니다")
                if (onPick != null) {
                    onPick(info.id)
                } else {
                    (activity as? ReaderHost)?.applySettings(Settings.reader.copy(fontId = info.id))
                }
            }.onFailure { e ->
                activity.toast(ErrorText.fontImport(e))
            }
        }
    }
}

/**
 * Headless platform fragment that runs the SAF font picker and receives its result, so the reader activity
 * doesn't need to forward onActivityResult. Public with a no-arg constructor (framework re-instantiation).
 */
@Suppress("DEPRECATION")
class FontImportFragment : Fragment() {
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launched = savedInstanceState?.getBoolean("launched") ?: false
        if (!launched) {
            launched = true
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("font/ttf", "font/otf", "font/sfnt", "font/collection", "application/x-font-ttf",
                        "application/x-font-otf", "application/font-sfnt", "application/vnd.ms-opentype", "application/octet-stream"),
                )
            try {
                startActivityForResult(intent, REQ)
            } catch (_: Exception) {
                pending = null
                pendingActivity = null
                activity?.toast("파일 선택 화면을 열 수 없습니다")
                finish()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("launched", launched)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ) return
        val act = activity
        val uri = data?.data
        val cb = if (act != null && act === pendingActivity?.get()) pending else null
        pending = null
        pendingActivity = null
        if (act != null && resultCode == Activity.RESULT_OK && uri != null) FontChooser.importFont(act, uri, cb)
        finish()
    }

    private fun finish() {
        runCatching { fragmentManager?.beginTransaction()?.remove(this)?.commitAllowingStateLoss() }
    }

    companion object {
        private const val REQ = 0x7F01
        private const val TAG = "readeraplus.fontimport"
        /** Callback of the running import (captures the settings popup); cleared on every exit path. */
        private var pending: ((String) -> Unit)? = null
        /** Owning activity of [pending]; prevents invoking a stale callback after activity recreation. */
        private var pendingActivity: java.lang.ref.WeakReference<Activity>? = null

        fun start(activity: Activity, onPick: (String) -> Unit) {
            pending = onPick
            pendingActivity = java.lang.ref.WeakReference(activity)
            val fm = activity.fragmentManager
            fm.findFragmentByTag(TAG)?.let { old -> runCatching { fm.beginTransaction().remove(old).commitNowAllowingStateLoss() } }
            runCatching { fm.beginTransaction().add(FontImportFragment(), TAG).commitAllowingStateLoss() }
                .onFailure {
                    pending = null
                    pendingActivity = null
                    activity.toast("파일 선택 화면을 열 수 없습니다")
                }
        }
    }
}
