package ceui.pixiv.download.maintenance

import android.net.Uri
import android.provider.DocumentsContract as Docs
import org.junit.Assert.*
import org.junit.Test

class RestoreTreesTest {
    private fun tree(id: String) = Docs.buildTreeDocumentUri(ArchiveRestore.LOCAL, id)

    @Test fun cleanupOnlyOffersLocalReadWriteSubtrees() {
        val id = "primary:Pictures/Gallery/owner/图图"
        val uri = tree(id)
        assertEquals(id, CleanupGrant.from(uri, true, true)?.id)
        assertNull(CleanupGrant.from(uri, false, true))
        assertNull(CleanupGrant.from(uri, true, false))
        assertNull(CleanupGrant.from(tree("primary:"), true, true))
        assertNull(CleanupGrant.from(tree("primary:Pictures/../other"), true, true))
        assertNull(CleanupGrant.from(Docs.buildTreeDocumentUri("cloud", id), true, true))
        assertNull(CleanupGrant.from(Docs.buildDocumentUriUsingTree(uri, id), true, true))
    }

    @Test fun twoPickerResultsAndLostPermission() {
        val initial = RestoreTrees()
        assertFalse(initial.ready)
        val source = tree("primary:Pictures/作者")
        val first = initial.copy(source = source)
        assertFalse(first.supported)
        assertNull(first.target)
        val target = tree("primary:Elsewhere/All")
        val both = first.copy(target = target)
        assertTrue(both.authorized(setOf(source, target)))
        assertFalse(both.authorized(setOf(source)))
        assertFalse(both.authorized(setOf(target)))
        assertTrue(first.copy(target = source).authorized(setOf(source)))
        assertFalse(first.copy(target = tree("ABCD-1234:All")).supported)
        assertTrue(RestoreTrees(tree("ABCD-1234:A"), tree("ABCD-1234:B")).supported)
        assertFalse(first.copy(target = Docs.buildTreeDocumentUri("other", "primary:All")).supported)
    }

    @Test fun journalRoundTripKeepsTargetGrant() {
        val target = tree("primary:My Album")
        val dest = Docs.buildDocumentUriUsingTree(target, Docs.getTreeDocumentId(target) + "/原名.jpg")
        val recovered = Uri.parse(dest.toString())
        assertEquals("primary:My Album", Docs.getTreeDocumentId(recovered))
        assertEquals("primary:My Album/原名.jpg", Docs.getDocumentId(recovered))
    }

    @Test fun directoryAndFileCapabilitiesAreDistinct() {
        assertFalse(RestoreTrees.writable(0))
        assertFalse(RestoreTrees.movable(Docs.Document.FLAG_SUPPORTS_WRITE))
        assertTrue(RestoreTrees.writable(Docs.Document.FLAG_DIR_SUPPORTS_CREATE))
        assertTrue(RestoreTrees.movable(Docs.Document.FLAG_SUPPORTS_MOVE))
    }

    @Test fun skipOnlyNestedDestination() {
        val root = "primary:Pictures"
        assertNull(ArchiveRestore.excluded(root, root))
        assertNull(ArchiveRestore.excluded(root, "primary:Pictures2"))
        assertEquals("$root/All", ArchiveRestore.excluded(root, "$root/All"))
    }
}
