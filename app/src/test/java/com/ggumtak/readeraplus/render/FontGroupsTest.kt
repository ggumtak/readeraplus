package com.ggumtak.readeraplus.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * [FontGroups]: which group a font is listed under on the font screens (웹소설 추천 / 일반 글꼴 / 내 글꼴), the fixed
 * group order, and the bundled catalog behind it.
 */
class FontGroupsTest {

    private fun info(id: String, source: FontSource) = FontInfo(id, id, source, "")

    private fun ids(s: FontGroups.Section<FontInfo>) = s.items.map { it.id }

    @Test
    fun aFontsGroupFollowsItsSourceAndTheCatalog() {
        assertEquals(FontGroup.WEB_NOVEL, FontGroups.of("ridibatang", FontSource.BUNDLED))
        assertEquals(FontGroup.WEB_NOVEL, FontGroups.of("notosanskr", FontSource.BUNDLED))
        assertEquals(FontGroup.GENERAL, FontGroups.of("pretendard", FontSource.BUNDLED))
        assertEquals(FontGroup.GENERAL, FontGroups.of(FontCatalog.SYSTEM_SERIF, FontSource.SYSTEM))
        assertEquals(FontGroup.GENERAL, FontGroups.of(FontCatalog.SYSTEM_SANS, FontSource.SYSTEM))
        assertEquals(FontGroup.USER, FontGroups.of("user:Foo.ttf", FontSource.USER))
        // The source decides first: a user font is never "recommended", whatever its id.
        assertEquals(FontGroup.USER, FontGroups.of("ridibatang", FontSource.USER))
        // An id the catalog doesn't know (a font removed in an update) falls into 일반 글꼴.
        assertEquals(FontGroup.GENERAL, FontGroups.of("gone", FontSource.BUNDLED))
    }

    @Test
    fun groupsComeInAFixedOrderAndKeepTheirItemsOrder() {
        val list = listOf(
            info("user:B.ttf", FontSource.USER),
            info("pretendard", FontSource.BUNDLED),
            info("user:A.ttf", FontSource.USER),
            info("maruburi", FontSource.BUNDLED),
            info(FontCatalog.SYSTEM_SERIF, FontSource.SYSTEM),
            info("ridibatang", FontSource.BUNDLED),
            info("suit", FontSource.BUNDLED),
        )
        val s = FontGroups.sections(list) { it }
        assertEquals(listOf(FontGroup.WEB_NOVEL, FontGroup.GENERAL, FontGroup.USER), s.map { it.group })
        assertEquals(listOf("maruburi", "ridibatang"), ids(s[0]))
        assertEquals(listOf("pretendard", FontCatalog.SYSTEM_SERIF, "suit"), ids(s[1]))
        assertEquals(listOf("user:B.ttf", "user:A.ttf"), ids(s[2]))
        assertEquals(list.size, s.sumOf { it.items.size })
    }

    @Test
    fun emptyGroupsAreLeftOut() {
        assertEquals(0, FontGroups.sections(emptyList<FontInfo>()) { it }.size)
        val noUser = FontGroups.sections(listOf(info("suit", FontSource.BUNDLED), info("kopubbatang", FontSource.BUNDLED))) { it }
        assertEquals(listOf(FontGroup.WEB_NOVEL, FontGroup.GENERAL), noUser.map { it.group })
        val userOnly = FontGroups.sections(listOf(info("user:A.ttf", FontSource.USER))) { it }
        assertEquals(listOf(FontGroup.USER), userOnly.map { it.group })
    }

    @Test
    fun sectionsWorkOnAnyItemType() {
        // FontChooser groups (font, typeface) pairs: the items themselves come back, not their FontInfo.
        val pairs = listOf(info("suit", FontSource.BUNDLED) to 1, info("ridibatang", FontSource.BUNDLED) to 2)
        val s = FontGroups.sections(pairs) { it.first }
        assertEquals(listOf(listOf(2), listOf(1)), s.map { sec -> sec.items.map { it.second } })
    }

    @Test
    fun theHeadersReadInKorean() {
        assertEquals(listOf("웹소설 추천", "일반 글꼴", "내 글꼴"), FontGroup.entries.map { it.label })
    }

    @Test
    fun theWebNovelGroupIsTheseSevenFontsInThisOrder() {
        val all = FontCatalog.BUNDLED.map { info(it.id, FontSource.BUNDLED) }
        val s = FontGroups.sections(all) { it }
        assertEquals(
            listOf("ridibatang", "nanummyeongjo", "kopubbatang", "maruburi", "iropkebatang", "gowunbatang", "notosanskr"),
            ids(s[0]),
        )
        assertEquals(FontGroup.WEB_NOVEL, s[0].group)
        assertEquals(listOf("bareonbatang", "nanumbarungothic", "pretendard", "suit"), ids(s[1]))
        // The recommended fonts lead the catalog, so FontManager.fonts() needs no reordering.
        assertEquals(ids(s[0]) + ids(s[1]), FontCatalog.BUNDLED.map { it.id })
    }

    @Test
    fun existingIdsNamesAndFilesAreUnchanged() {
        // Saved settings and cached page counts are keyed by these: a rename would lose the reader's font.
        val byId = FontCatalog.BUNDLED.associateBy { it.id }
        val kept = mapOf(
            "ridibatang" to listOf("리디바탕", "fonts/RIDIBatang.otf", null),
            "nanummyeongjo" to listOf("나눔명조", "fonts/NanumMyeongjo.ttf", "fonts/NanumMyeongjoBold.ttf"),
            "maruburi" to listOf("마루 부리", "fonts/MaruBuri-Regular.otf", "fonts/MaruBuri-Bold.otf"),
            "iropkebatang" to listOf("이롭게 바탕", "fonts/IropkeBatangM.otf", null),
            "bareonbatang" to listOf("학교안심 바른바탕", "fonts/HakgyoansimBareonbatangR.otf", "fonts/HakgyoansimBareonbatangB.otf"),
            "nanumbarungothic" to listOf("나눔바른고딕", "fonts/NanumBarunGothic.otf", "fonts/NanumBarunGothicBold.otf"),
            "pretendard" to listOf("프리텐다드", "fonts/Pretendard-Regular.otf", "fonts/Pretendard-Bold.otf"),
            "suit" to listOf("SUIT", "fonts/SUIT-Regular.otf", "fonts/SUIT-Bold.otf"),
        )
        for ((id, e) in kept) {
            val b = byId.getValue(id)
            assertEquals(id, e, listOf(b.name, b.regular, b.bold))
        }
        assertEquals("nanummyeongjo", FontCatalog.DEFAULT_ID)
        val added = byId.getValue("notosanskr")
        assertEquals(listOf("본고딕", "fonts/NotoSansKR-Regular.otf", null), listOf(added.name, added.regular, added.bold))
        assertTrue("본고딕 is a sans face", !added.serif)
    }

    @Test
    fun bundledIdsAreUnique() {
        val ids = FontCatalog.BUNDLED.map { it.id }
        assertEquals(ids.toSet().size, ids.size)
        assertTrue(FontCatalog.SYSTEM_SERIF !in ids && FontCatalog.SYSTEM_SANS !in ids)
    }

    @Test
    fun everyBundledFileIsShipped() {
        val assets = listOf("app/src/main/assets", "src/main/assets").map(::File).firstOrNull { it.isDirectory }
        assumeTrue("assets not found from ${File("").absolutePath}", assets != null)
        for (b in FontCatalog.BUNDLED) for (path in listOfNotNull(b.regular, b.bold)) {
            assertTrue("${b.id}: $path", File(assets, path).isFile)
        }
    }
}
