package ceui.pixiv.download.maintenance

import org.junit.Assert.*
import org.junit.Test

class ArtistFoldersTest {
    @Test fun defaultAndMissingMetadata() {
        assertEquals("Alice (42)", ArtistFolders.render(ArtistFolders.DEFAULT, 42, "Alice"))
        assertEquals("UID (42)", ArtistFolders.render(ArtistFolders.DEFAULT, 42, ""))
        assertNull(ArtistFolders.render(ArtistFolders.DEFAULT, 0, "Alice"))
    }

    @Test fun customFoldersKeepMetadataInsideOneSegment() {
        assertEquals("Alice_42", ArtistFolders.render("{author}_{author_id}", 42, "Alice"))
        assertEquals("UID-42", ArtistFolders.render("UID-{author_id}", 42, ""))
        assertEquals("作者/42_A_B_{author_id}",
            ArtistFolders.render("作者/{author_id}_{author}", 42, "A/B:{author_id}"))
    }

    @Test fun unsafeOrAmbiguousInputs() {
        for (part in listOf("", "/", "../", "./", "a//", "C:/", "\\", "x?", "{pid}", "{", "}",
            "x/".repeat(10), "a".repeat(200))) {
            val pattern = if (part.isEmpty()) "{author}" else part + "{author_id}"
            assertNull(pattern, ArtistFolders.render(pattern, 42, "Alice"))
        }
        assertNull(ArtistFolders.render("{author_id}/", 42, "Alice"))
    }

    @Test fun repeatAndChangedTemplatePreserveArchives() {
        val history = mapOf(ArtistFolders.key("primary:Images/作者/42_Alice") to 42L)
        assertTrue(ArtistFolders.archived("primary:Images/作者/42_Alice/sub/a.png", history))
        assertTrue(ArtistFolders.archived("primary:Images/Old (42)/a.png", history))
        assertFalse(ArtistFolders.archived("primary:Images/作者/42_Alice2/a.png", history))
        assertEquals(42L, ArtistFolders.legacyUid("Old (42)"))
    }

    @Test fun existingAndPlannedDuplicatesStayUntouched() {
        val files = mutableSetOf("a.png")
        assertFalse(ArtistFolders.reserve(files, "A.png"))
        assertTrue(ArtistFolders.reserve(files, "B.jpg"))
        assertFalse(ArtistFolders.reserve(files, "b.JPG"))
    }
}
