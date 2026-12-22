package ceui.pixiv.download.maintenance

import android.net.Uri
import android.provider.DocumentsContract as Docs

/** Keep the two grants independent, even when both IDs name the same directory. */
internal data class RestoreTrees(val source: Uri? = null, val target: Uri? = null) {
    val ready get() = source != null && target != null
    val supported get() = source != null && target != null &&
        ArchiveRestore.supported(source.authority, target.authority,
            Docs.getTreeDocumentId(source), Docs.getTreeDocumentId(target))

    fun authorized(grants: Set<Uri>) = supported && source in grants && target in grants

    companion object {
        fun writable(flags: Int) = flags and Docs.Document.FLAG_DIR_SUPPORTS_CREATE != 0
        fun movable(flags: Int) = flags and Docs.Document.FLAG_SUPPORTS_MOVE != 0
    }
}
