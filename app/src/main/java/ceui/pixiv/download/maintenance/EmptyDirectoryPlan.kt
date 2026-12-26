package ceui.pixiv.download.maintenance

internal object EmptyDirectoryPlan {
    data class Node(val id: String, val device: Long, val inode: Long)
    data class Listing(val dirs: List<String>, val blocked: Boolean)
    data class Preview(val candidates: List<Node>, val unavailable: List<String>, val kept: Int)

    fun valid(name: String) = name.isNotBlank() && !name.startsWith('.') &&
        name.none { it in "/\\:\u0000" || it.isISOControl() } && name.toByteArray().decodeToString() == name

    fun scan(root: String, protected: Set<String>, list: (String) -> Listing?,
             identify: (String) -> Node?, checkActive: () -> Unit): Preview {
        val candidates = mutableListOf<Node>()
        val unavailable = mutableListOf<String>()
        var kept = 0
        var visited = 0
        fun visit(id: String, depth: Int): Boolean {
            checkActive()
            if (++visited > 100000) error("Directory limit")
            if (depth > 32 || depth > 0 && id.lowercase() in protected) {
                kept++
                return false
            }
            val listing = list(id)
            if (listing == null) {
                if (depth == 0) error("Unreadable root")
                unavailable.add(id)
                return false
            }
            var empty = !listing.blocked
            for (name in listing.dirs) {
                if (!valid(name) || !visit("$id/$name", depth + 1)) empty = false
            }
            if (depth == 0) return false
            if (!empty) {
                kept++
                return false
            }
            val node = identify(id)
            if (node == null) unavailable.add(id) else candidates.add(node)
            return node != null
        }
        visit(root, 0)
        return Preview(candidates, unavailable, kept)
    }
}
