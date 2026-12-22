package ceui.pixiv.download.maintenance

/** Paths are ExternalStorageProvider document IDs, never arbitrary SAF URIs. */
internal object ArchiveRestore {
    const val LOCAL = "com.android.externalstorage.documents"

    fun supported(source: String?, target: String?, sourceId: String, targetId: String): Boolean =
        source == LOCAL && target == source && ':' in sourceId && ':' in targetId &&
            sourceId.substringBefore(':').equals(targetId.substringBefore(':'), ignoreCase = true)

    fun excluded(source: String, target: String): String? =
        target.takeIf { it.startsWith(prefix(source), ignoreCase = true) && !it.equals(source, true) }

    fun prefix(root: String) = if (root.endsWith(':')) root else "$root/"

    fun relative(root: String, id: String, name: String): String? {
        if (root.isBlank() || ':' !in root || !id.startsWith(prefix(root))) return null
        val parts = id.removePrefix(prefix(root)).split('/')
        if (parts.last() != name || parts.any { it.isBlank() || it.startsWith('.') || '\\' in it || ':' in it })
            return null
        return parts.dropLast(1).joinToString("/")
    }

    fun trusted(parent: String, owner: Long?, recordedUid: Long?, moved: Boolean): Boolean {
        val legacy = ArtistFolders.legacyUid(parent.substringAfterLast('/'))
        val uid = owner ?: legacy ?: return false
        if (uid <= 0 || legacy != null && legacy != uid) return false
        return if (recordedUid != null) recordedUid == uid else owner != null && moved
    }

    fun includes(scope: String, parent: String) =
        scope.isEmpty() || parent == scope || parent.startsWith("$scope/")

    fun stamp(size: Long, time: Long) = "$size/$time"
}
