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
        fun candidate(folder: String, name: String): Pair<String, ArtistOrganizer.Move> {
            val uri = Docs.buildDocumentUriUsingTree(tree, "$root/$folder/$name")
            val parent = requireNotNull(ArchiveRestore.relative(Docs.getTreeDocumentId(tree),
                Docs.getDocumentId(uri), name))
            return parent to ArtistOrganizer.Move(ScannedFile(uri, name, 10, 12), null, "",
                ArtistResolver.Proof.RECORD, 0)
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
}
