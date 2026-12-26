package ceui.pixiv.download.maintenance

import android.net.Uri
import android.provider.DocumentsContract as Docs

internal class CleanupGrant private constructor(val uri: Uri, val id: String) {
    companion object {
        fun from(uri: Uri, read: Boolean, write: Boolean): CleanupGrant? {
            if (!read || !write || uri.scheme != "content" || uri.authority != ArchiveRestore.LOCAL ||
                uri.pathSegments.size != 2 || !Docs.isTreeUri(uri)) return null
            val id = Docs.getTreeDocumentId(uri)
            if (id.substringBefore(':').isBlank() || ':' !in id ||
                !id.substringAfter(':').split('/').all(EmptyDirectoryPlan::valid)) return null
            return CleanupGrant(uri, id)
        }
    }
}
