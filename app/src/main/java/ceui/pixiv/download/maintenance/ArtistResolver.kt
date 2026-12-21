package ceui.pixiv.download.maintenance

import ceui.pixiv.download.importer.TemplateMatcher

/** Local evidence only. A work with conflicting owners stays quarantined for the entire scan. */
internal class ArtistResolver(private val templates: List<TemplateMatcher>) {
    data class Fields(val shape: String, val values: List<Long>)
    enum class Proof { RECORD, TEMPLATE, PAIR, LEARNED, CALIBRATED, UNKNOWN, CONFLICT }
    data class Decision(val uid: Long?, val proof: Proof)
    private val owners = HashMap<Long, Long>()
    private val artists = HashMap<Long, String>()
    private val samples = HashMap<String, Sample>()
    private class Sample(var column: Int, val pids: MutableSet<Long> = mutableSetOf())

    fun remember(pid: Long, uid: Long, name: String) {
        if (pid <= 0 || uid <= 0) return
        owners[pid] = if ((owners[pid] ?: uid) == uid) uid else 0
        if (name.isNotBlank() && uid !in artists) artists[uid] = name
    }

    fun artist(uid: Long) = artists[uid].orEmpty()

    // Count independent works, never multiple pages of one work as separate votes.
    fun observe(filename: String, pid: Long) {
        if (pid <= 0) return
        val fields = fields(filename)
        val column = fields.values.indices.singleOrNull { fields.values[it] == pid } ?: -1
        val sample = samples.getOrPut(fields.shape) { Sample(column) }
        if (column != sample.column) sample.column = -1
        if (sample.pids.size < 3) sample.pids.add(pid)
    }

    /** Positive rule = one-based PID field, negative = one-based UID field, zero = leave in place. */
    fun decide(filename: String, recordedPid: Long?, rule: Int?, f: Fields = fields(filename), confirmedUid: Long? = null): Decision {
        val unknown = Decision(null, Proof.UNKNOWN)
        val conflict = Decision(null, Proof.CONFLICT)
        if (rule == 0) return unknown
        val ids = f.values
        if (recordedPid != null) {
            if (recordedPid <= 0 || owners[recordedPid] == 0L) return conflict
            val owner = owners[recordedPid] ?: return unknown
            if (rule != null && (if (rule > 0) ids.getOrNull(rule - 1) != recordedPid
                    else ids.getOrNull(-rule - 1) != owner)) return conflict
            return Decision(owner, Proof.RECORD)
        }
        if (ids.isEmpty()) return unknown
        val candidates = ids.filter { it in owners }.distinct()
        if (candidates.any { owners[it] == 0L }) return conflict
        val ownerHints = ids.filter { it in artists }.distinct()
        if (rule != null) {
            val id = ids.getOrNull(kotlin.math.abs(rule) - 1) ?: return unknown
            val uid = if (rule > 0) owners[id] else id.takeIf {
                it in artists || (it == confirmedUid && it !in owners)
            }
            if (uid == null) return unknown
            if (ownerHints.any { it != uid && it != id } ||
                candidates.any { it != uid && owners[it] != uid }) return conflict
            return Decision(uid, Proof.CALIBRATED)
        }
        if (candidates.size > 1) return conflict
        val pid = candidates.singleOrNull() ?: return unknown
        val uid = owners.getValue(pid)
        if (ownerHints.any { it != uid } || pid in ownerHints) return conflict
        if (uid in ids) return Decision(uid, Proof.PAIR)
        val sample = samples[f.shape]
        if (sample != null && sample.column < 0) return conflict
        if (sample != null && sample.pids.size >= 3) {
            if (ids.getOrNull(sample.column) != pid) return conflict
            return Decision(uid, Proof.LEARNED)
        }
        // A lone number may be a date, UID or camera counter. Require a page/ID marker or an
        // exact author field as well as local metadata. Never trust NameParser's first-hit heuristic.
        if (ids.size != 1 || pid < 10000L) return unknown
        if (PID_LABEL.find(filename)?.groupValues?.get(1)?.toLongOrNull() == pid) return Decision(uid, Proof.TEMPLATE)
        for (matcher in templates) {
            val hit = matcher.match(filename) ?: continue
            if (hit.illustId == pid && (hit.artistId == null || hit.artistId == uid) &&
                (hit.printedPage != null || hit.artistId == uid ||
                    (artist(uid).isNotBlank() && "{author}" in hit.source &&
                        filename.split('_').contains(artist(uid))))) return Decision(uid, Proof.TEMPLATE)
        }
        return unknown
    }

    companion object {
        private val PID_LABEL = Regex("""(?i)(?:^|[^a-z])(?:pid|illust)[ _=-]*([0-9]{5,12})(?![0-9])""")
        private val parts = Regex("""(?i)(?<![a-z])(?:pid|uid|illust|artist|author|p)(?=[ _=-]*[0-9])|[0-9]+|[\p{L}\p{M}]+""")
        private val date = Regex("""(?:19|20)\d\d(?:0[1-9]|1[012])(?:0[1-9]|[12]\d|3[01])""")
        private val page = Regex("""(?i)(?:^|[^a-z])p$""")
        private val dimensions = Regex("""(?i)\d{2,6}(?:px)?[x×*]\d{2,6}(?:px)?|\d+px""")
        private val timestamp = Regex("""(?:19|20)\d{6}[_ -]\d{6}(?!\d)""")

        fun fields(filename: String): Fields {
            val body = filename.substringBeforeLast('.')
            val ignored = (dimensions.findAll(body) + timestamp.findAll(body)).map { it.range }.toList()
            val ids = ArrayList<Long>()
            val shape = parts.replace(body) { m ->
                val value = m.value
                if (!value.first().isDigit()) {
                    when (val word = value.lowercase()) {
                        "pid", "uid", "artist", "author", "illust", "p" -> word
                        else -> "文"
                    }
                } else if (value.length > 12 || value.startsWith('0') || date.matches(value) ||
                    ignored.any { m.range.first in it } || page.containsMatchIn(body.take(m.range.first)) ||
                    (body.getOrNull(m.range.first - 1) == '(' && body.getOrNull(m.range.last + 1) == ')'
                        && value.length <= 3)) {
                    "·"
                } else {
                    ids.add(value.toLong())
                    "#${ids.size}"
                }
            }
            return Fields(shape, ids)
        }
    }
}
