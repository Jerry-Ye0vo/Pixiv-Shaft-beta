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
    @Test fun sameRootDirectFilesStayButPhysicalSubfoldersAreEligible() {
        val direct = requireNotNull(ArchiveRestore.location(root, root, "$root/root.jpg", "root.jpg"))
        assertTrue(direct.already)
        assertEquals(root, direct.parentId)
        val sub = requireNotNull(ArchiveRestore.location(root, root, "$root/旧画师/old.jpg", "old.jpg"))
        assertFalse(sub.already)
        assertEquals("旧画师", sub.relativeParent)
        val trusted = requireNotNull(ArchiveRestore.location(root, root, "$root/作者 (42)/known.jpg", "known.jpg"))
        val entries = listOf(
            ArchiveRestore.Candidate(sub.relativeParent, "old.jpg", "unknown", false, true),
            ArchiveRestore.Candidate(trusted.relativeParent, "known.jpg", "known", true, true)
        )
        assertEquals(listOf("known"), ArchiveRestore.select(entries, setOf("root.jpg"), "", false).moves)
        assertEquals(listOf("unknown", "known"), ArchiveRestore.select(entries, setOf("root.jpg"), "", true).moves)
        assertEquals(listOf("unknown"), ArchiveRestore.select(entries, emptySet(), "旧画师", true).moves)
        assertTrue(ArchiveRestore.select(entries, emptySet(), "旧画师", false).moves.isEmpty())
        assertEquals(listOf("作者 (42)"), ArchiveRestore.scopes(entries, false))
        assertEquals(setOf("旧画师", "作者 (42)"), ArchiveRestore.scopes(entries, true).toSet())
    }

    @Test fun explicitSelectionStillBlocksDuplicatesUnsupportedAndContradictoryRecords() {
        val entries = listOf(
            ArchiveRestore.Candidate("A", "Taken.JPG", "already occupied", false, true),
            ArchiveRestore.Candidate("A", "New.jpg", "move", false, true),
            ArchiveRestore.Candidate("A/nested", "NEW.JPG", "duplicate", true, true),
            ArchiveRestore.Candidate("A", "unsupported.jpg", "blocked", false, false),
            ArchiveRestore.Candidate("A", "bad.jpg", "record conflict", false, false, true),
            ArchiveRestore.Candidate("AB", "other.jpg", "outside", false, true)
        )
        val selected = ArchiveRestore.select(entries, setOf("taken.jpg"), "A", true)
        assertEquals(listOf("move"), selected.moves)
        assertEquals(2, selected.duplicates)
        assertEquals(1, selected.unsupported)
        assertEquals(1, selected.recordConflicts)
        assertEquals(1, selected.unverified)
        assertEquals(listOf("duplicate"), ArchiveRestore.select(entries, setOf("taken.jpg"), "", false).moves)
        assertTrue(ArchiveRestore.select(entries, setOf("taken.jpg"), "AB", false).moves.isEmpty())
    }

    @Test fun nestedDestinationExcludedAndSeparateRootDirectFilesCanMove() {
        val target = "$root/All"
        assertNull(ArchiveRestore.location(root, target, "$target/a.jpg", "a.jpg"))
        assertNull(ArchiveRestore.location(root, target, "$target/Sub/a.jpg", "a.jpg"))
        assertNull(ArchiveRestore.location(root, target, "$root/.private/a.jpg", "a.jpg"))
        assertFalse(requireNotNull(ArchiveRestore.location(root, target, "$root/All2/a.jpg", "a.jpg")).already)
        assertFalse(requireNotNull(ArchiveRestore.location(root, target, "$root/a.jpg", "a.jpg")).already)
        assertEquals("primary:", ArchiveRestore.location("primary:", "primary:", "primary:a.jpg", "a.jpg")?.parentId)
    }

    @Test fun largeArchiveUnknownFilesAreNotLostAndRootNamesAreReserved() {
        val occupied = (0 until 64000).mapTo(hashSetOf()) { "root$it.jpg" }
        val entries = (0 until 3500).map { i ->
            ArchiveRestore.Candidate("older/$i", "nested$i.jpg", i, false, true)
        }
        assertTrue(ArchiveRestore.select(entries, occupied, "", false).moves.isEmpty())
        val selected = ArchiveRestore.select(entries, occupied, "", true)
        assertEquals(3500, selected.moves.size)
        assertEquals(3500, selected.unverified)
        assertEquals(0, selected.duplicates)
        assertEquals(64000, occupied.size)
    }
}
