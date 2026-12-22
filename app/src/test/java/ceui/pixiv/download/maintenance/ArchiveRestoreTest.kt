package ceui.pixiv.download.maintenance

import org.junit.Assert.*
import org.junit.Test

class ArchiveRestoreTest {
    private val root = "primary:ShaftImages"

    @Test fun rootAndNestedScopes() {
        assertEquals("", ArchiveRestore.relative(root, "$root/a.jpg", "a.jpg"))
        assertEquals("作者/42_A", ArchiveRestore.relative(root, "$root/作者/42_A/a.jpg", "a.jpg"))
        assertTrue(ArchiveRestore.includes("", "作者/42_A"))
        assertTrue(ArchiveRestore.includes("作者", "作者/42_A"))
        assertFalse(ArchiveRestore.includes("作者", "作者2/42_A"))
    }

    @Test fun rejectsUnknownTreesHiddenAndMismatchedFiles() {
        for (id in listOf("other:ShaftImages/a.jpg", "${root}2/a.jpg", "$root/.private/a.jpg",
            "$root/../a.jpg", "$root/b.jpg", "$root//a.jpg")) {
            assertNull(ArchiveRestore.relative(root, id, "a.jpg"))
        }
        assertNull(ArchiveRestore.relative(root, "$root/.a.jpg", ".a.jpg"))
        assertNull(ArchiveRestore.relative("", "/a.jpg", "a.jpg"))
    }

    @Test fun archiveRequiresEvidenceForThisFile() {
        assertTrue(ArchiveRestore.trusted("Old (42)", null, 42, false))
        assertFalse(ArchiveRestore.trusted("Old (42)", null, 43, false))
        assertFalse(ArchiveRestore.trusted("Old (42)", null, null, false))
        assertFalse(ArchiveRestore.trusted("Camera", null, 42, false))
        assertTrue(ArchiveRestore.trusted("作者/UID-42", 42, 42, false))
        assertTrue(ArchiveRestore.trusted("作者/UID-42", 42, null, true))
        assertFalse(ArchiveRestore.trusted("作者/UID-42", 42, null, false))
        assertFalse(ArchiveRestore.trusted("作者/UID-42", 42, 43, true))
    }
}
