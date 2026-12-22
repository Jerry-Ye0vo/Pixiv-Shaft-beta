package ceui.pixiv.download.maintenance

import ceui.pixiv.download.sanitize.FsSanitizer

internal object ArtistFolders {
    const val DEFAULT = "{author} ({author_id})"
    private const val ID = "{author_id}"
    private val token = Regex("""\{author(?:_id)?\}""")
    private val legacy = Regex(""".+ \(([0-9]+)\)""")

    fun legacyUid(segment: String) = legacy.matchEntire(segment)?.groupValues?.get(1)?.toLongOrNull()

    fun render(pattern: String, uid: Long, author: String): String? {
        if (uid <= 0 || pattern.length > 512 || ID !in pattern) return null
        val parts = pattern.split('/')
        if (parts.size > 10) return null
        val label = FsSanitizer.cleanSegment(author.ifBlank { "UID" }.take(42).dropLastWhile { it.isHighSurrogate() })
        return parts.map { part ->
            val literal = token.replace(part, "x")
            if (part.isBlank() || '{' in literal || '}' in literal ||
                FsSanitizer.cleanSegment(literal) != literal) return null
            // Never truncate a UID or reinterpret braces and separators from metadata.
            val rendered = token.replace(part) { if (it.value == ID) uid.toString() else label }
            if (FsSanitizer.cleanSegment(rendered) != rendered) return null
            if (legacyUid(rendered)?.let { it != uid } == true) return null
            rendered
        }.joinToString("/")
    }

    fun key(id: String) = "archive/${id.lowercase()}"

    // Document IDs survive selecting a different subtree and changing templates.
    fun archived(id: String, history: Map<String, *>): Boolean {
        val volume = id.substringBefore(':') + ":"
        var path = ""
        for (part in id.substringAfter(':').split('/').dropLast(1)) {
            path = if (path.isEmpty()) part else "$path/$part"
            if (legacy.matches(part) || history.containsKey(key(volume + path))) return true
        }
        return false
    }

    fun reserve(files: MutableSet<String>, name: String) = files.add(name.lowercase())
}
