package ceui.pixiv.download.maintenance

import android.provider.DocumentsContract as Docs
import androidx.test.ext.junit.runners.AndroidJUnit4
import ceui.pixiv.download.importer.ScannedFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveRestoreInstrumentedTest {
    @Test fun selectionRebuildsReservationsAfterCancelAndPartialCompletion() {
        val root = "primary:ShaftImages"
        val tree = Docs.buildTreeDocumentUri("com.android.externalstorage.documents", root)
        fun candidate(folder: String, name: String, verified: Boolean = true): ArchiveRestore.Candidate<ArtistOrganizer.Move> {
            val uri = Docs.buildDocumentUriUsingTree(tree, "$root/$folder/$name")
            val parent = requireNotNull(ArchiveRestore.relative(Docs.getTreeDocumentId(tree),
                Docs.getDocumentId(uri), name))
            return ArchiveRestore.Candidate(parent, name,
                ArtistOrganizer.Move(ScannedFile(uri, name, 10, 12), null, "",
                    ArtistResolver.Proof.RECORD, 0), verified, true)
        }
        val occupied = setOf("taken.jpg")
        val preview = ArtistOrganizer.Restore(4, occupied)
        preview.candidates.add(candidate("Old (42)", "A.jpg"))
        preview.candidates.add(candidate("作者/UID-43", "a.jpg"))
        preview.candidates.add(candidate("作者/UID-43", "Taken.JPG"))
        assertEquals(2, preview.select("").conflicts)
        assertEquals("a.jpg", preview.select("作者").moves.single().file.displayName)
        assertEquals("A.jpg", preview.select("").moves.single().file.displayName)
        val resumed = ArtistOrganizer.Restore(4, occupied + "a.jpg")
        resumed.candidates.addAll(preview.candidates.drop(1))
        assertTrue(resumed.select("").moves.isEmpty())
    }

    @Test fun physicalFolderChoiceWithSameRootReachesRestorePlanWithoutDownloadHistory() {
        val root = "primary:Pictures/TestLibrary"
        val tree = Docs.buildTreeDocumentUri(ArchiveRestore.LOCAL, root)
        fun row(id: String, name: String): ArchiveRestore.Candidate<ArtistOrganizer.Move>? {
            val location = ArchiveRestore.location(root, root, id, name) ?: return null
            if (location.already) return null
            val file = ScannedFile(Docs.buildDocumentUriUsingTree(tree, id), name, 10, 12)
            val move = ArtistOrganizer.Move(file, null, "", ArtistResolver.Proof.RECORD, 0)
            return ArchiveRestore.Candidate(location.relativeParent, name, move, false, true)
        }
        val preview = ArtistOrganizer.Restore(4, setOf("root.jpg"))
        preview.already = 1
        assertNull(row("$root/root.jpg", "root.jpg"))
        preview.candidates.add(requireNotNull(row("$root/旧画师/keep.jpg", "keep.jpg")))
        preview.candidates.add(requireNotNull(row("$root/旧画师/root.JPG", "root.JPG")))
        preview.candidates.add(requireNotNull(row("$root/其他/other.jpg", "other.jpg")))
        assertEquals(0, preview.select("").moves.size)
        assertEquals(1, preview.select("").already)
        val plan = preview.select("旧画师", includeUnverified = true)
        assertEquals("keep.jpg", plan.moves.single().file.displayName)
        assertNull(plan.moves.single().record)
        assertEquals(1, plan.conflicts)
        assertEquals(1, plan.unverified)
        assertEquals(1, plan.already)
        assertEquals(listOf("其他", "旧画师"), preview.scopes(true))
    }
}
