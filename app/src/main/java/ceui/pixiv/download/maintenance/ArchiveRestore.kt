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

    data class Location(val relativeParent: String, val parentId: String, val already: Boolean)

    /** Resolve real parent, not just whether the document URI lies under the target tree. */
    fun location(root: String, target: String, id: String, name: String): Location? {
        val parent = relative(root, id, name) ?: return null
        val parentId = if (parent.isEmpty()) root else prefix(root) + parent
        val excluded = excluded(root, target)
        if (excluded != null && (parentId.equals(excluded, true) ||
            parentId.startsWith(prefix(excluded), true))) return null
        return Location(parent, parentId, parentId.equals(target, true))
    }

    fun trusted(parent: String, owner: Long?, recordedUid: Long?, moved: Boolean): Boolean {
        val legacy = ArtistFolders.legacyUid(parent.substringAfterLast('/'))
        val uid = owner ?: legacy ?: return false
        if (uid <= 0 || legacy != null && legacy != uid) return false
        return if (recordedUid != null) recordedUid == uid else owner != null && moved
    }

    fun includes(scope: String, parent: String) =
        scope.isEmpty() || parent == scope || parent.startsWith("$scope/")

    /**
     * All entries must already have a safe relative path, be outside any excluded destination
     * subtree, and not be directly in the destination. Trust is evidence about archive history,
     * not proof that a user-selected physical directory can never be moved.
     */
    data class Candidate<T>(val parent: String, val name: String, val value: T,
                            val verified: Boolean, val supported: Boolean,
                            val recordConflict: Boolean = false)

    class Selection<T> {
        val moves = mutableListOf<T>()
        var duplicates = 0
        var unsupported = 0
        var recordConflicts = 0
        var unverified = 0
    }

    fun <T> select(candidates: List<Candidate<T>>, occupied: Set<String>, scope: String,
                   includeUnverified: Boolean): Selection<T> {
        val names = occupied.toMutableSet()
        val result = Selection<T>()
        for (candidate in candidates) {
            if (!includes(scope, candidate.parent) ||
                !includeUnverified && !candidate.verified) continue
            when {
                candidate.recordConflict -> result.recordConflicts++
                !candidate.supported -> result.unsupported++
                !ArtistFolders.reserve(names, candidate.name) -> result.duplicates++
                else -> {
                    result.moves.add(candidate.value)
                    if (!candidate.verified) result.unverified++
                }
            }
        }
        return result
    }

    fun <T> scopes(candidates: List<Candidate<T>>, includeUnverified: Boolean): List<String> {
        val paths = sortedSetOf<String>()
        for (candidate in candidates) {
            if (!includeUnverified && !candidate.verified) continue
            var path = candidate.parent
            while (path.isNotEmpty() && paths.add(path)) path = path.substringBeforeLast('/', "")
        }
        return paths.toList()
    }

    fun stamp(size: Long, time: Long) = "$size/$time"
}
