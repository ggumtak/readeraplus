package com.ggumtak.readeraplus.render

/** The groups the font lists show, in this order, each under a header reading [label]. */
enum class FontGroup(val label: String) { WEB_NOVEL("웹소설 추천"), GENERAL("일반 글꼴"), USER("내 글꼴") }

/**
 * Splits a font list into [FontGroup]s, the same way on every screen that lists fonts (the reader's 글꼴 chooser, its
 * drop-down in 보기 설정, 글꼴 관리). Pure: no Android classes.
 */
internal object FontGroups {
    private val webNovelIds: Set<String> = FontCatalog.BUNDLED.filter { it.webNovel }.mapTo(HashSet()) { it.id }

    /**
     * A font added by the user is [FontGroup.USER]; a bundled font marked [FontCatalog.Bundled.webNovel] is
     * [FontGroup.WEB_NOVEL]; everything else (the other bundled fonts and the system faces) is [FontGroup.GENERAL].
     * The source decides first, so a user font can never pass for a recommended one.
     */
    fun of(id: String, source: FontSource): FontGroup = when {
        source == FontSource.USER -> FontGroup.USER
        source == FontSource.BUNDLED && id in webNovelIds -> FontGroup.WEB_NOVEL
        else -> FontGroup.GENERAL
    }

    /** One group of a list and its [items], in the list's own order. */
    class Section<T>(val group: FontGroup, val items: List<T>)

    /**
     * [items] split into groups, always in [FontGroup] order (웹소설 추천, 일반 글꼴, 내 글꼴); inside a group the items
     * keep the order they came in (FontManager.fonts(): catalog order, user fonts by name, the system faces last).
     * Empty groups are left out.
     */
    fun <T> sections(items: List<T>, info: (T) -> FontInfo): List<Section<T>> {
        val groups = FontGroup.entries
        val buckets = Array(groups.size) { ArrayList<T>() }
        for (item in items) {
            val f = info(item)
            buckets[of(f.id, f.source).ordinal].add(item)
        }
        val out = ArrayList<Section<T>>(groups.size)
        for (g in groups) if (buckets[g.ordinal].isNotEmpty()) out.add(Section(g, buckets[g.ordinal]))
        return out
    }
}
