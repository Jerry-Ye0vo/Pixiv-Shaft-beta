package ceui.pixiv.download.maintenance

import ceui.pixiv.download.importer.PageBase
import ceui.pixiv.download.importer.TemplateMatcher
import org.junit.Assert.*
import org.junit.Test

class ArtistResolverTest {
    private val templates = listOf("{id}_p{page}.{ext}", "{title}_{id}_p{page}.{ext}",
        "{author_id}_{title}_{id}.{ext}").map { TemplateMatcher.compile(it, PageBase.ZERO)!! }
    private val index = ArtistResolver(templates).apply {
        remember(12345678, 45678, "sky")
        remember(87654321, 78901, "cloud")
    }

    @Test fun mixedLegacyOrdersAndPages() {
        for (file in listOf("12345678_p0.jpg", "测试_12345678_p2.png", "45678_海_12345678.jpg",
            "春_12345678_45678_1920px_1080px_20240801_123555.jpg", "UID45678-PID12345678.jpg")) {
            assertEquals(file, 45678L, index.decide(file, null, null).uid)
        }
        assertEquals(45678L, templates.last().match("45678_海_12345678.jpg")?.artistId)
    }

    @Test fun uncertainNumbersAndConflictsRemainUntouched() {
        for (file in listOf("photo_12345678.jpg", "12345678_87654321.jpg", "12345678_78901.jpg",
            "unknown.png", "12345678px.jpg", "12345678x1080.jpg", "12345678.jpg")) {
            assertNull(file, index.decide(file, null, null).uid)
        }
        index.remember(20240801, 45678, "sky")
        assertNull(index.decide("20240801_123555.jpg", null, 1).uid)
        index.remember(12345678, 78901, "cloud")
        assertNull(index.decide("12345678_p0.jpg", 12345678, null).uid)
    }

    @Test fun calibrationAndRecordProtection() {
        assertEquals(45678L, index.decide("old-12345678.jpg", null, 1).uid)
        assertEquals(45678L, index.decide("old-45678.jpg", null, -1).uid)
        assertNull(index.decide("old-99999.jpg", null, -1).uid)
        assertNull(index.decide("old-45678.jpg", 87654321, -1).uid)
        assertNull(index.decide("old-45678.jpg", 12345678, 0).uid)
        assertEquals(45678L, index.decide("no digits.jpg", 12345678, null).uid)
    }

    @Test fun manualConfirmationCannotGeneralizeToOtherUnknownIdsOrOverrideConflicts() {
        assertEquals(55555L, index.decide("old-55555.jpg", null, -1, confirmedUid = 55555).uid)
        assertNull(index.decide("old-55556.jpg", null, -1, confirmedUid = 55555).uid)
        assertNull(index.decide("old-55555.jpg", 12345678, -1, confirmedUid = 55555).uid)
        assertNull(index.decide("old-12345678.jpg", null, -1, confirmedUid = 12345678).uid)
    }

    @Test fun learnOnlyFromIndependentConsistentSamples() {
        val file = "海-12345678-秋.jpg"
        repeat(4) { index.observe("作品-33333-画师.png", 33333) }
        assertNull(index.decide(file, null, null).uid)
        index.observe("饭-44444-冬.jpg", 44444)
        index.observe("旅途-55555-秋天.webp", 55555)
        assertEquals(45678L, index.decide(file, null, null).uid)
        index.observe("新-33333-冬.png", 22222)
        assertNull(index.decide(file, null, null).uid)
    }
}
