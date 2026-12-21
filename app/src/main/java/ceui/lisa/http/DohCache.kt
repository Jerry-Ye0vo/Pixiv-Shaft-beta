package ceui.lisa.http

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/** Per-host single flight. Only the finite list of direct hosts can allocate a slot.
 * Swapping the generation prevents a late response from repopulating an invalidated entry.
 */
internal class DohCache(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    data class Result(val addresses: List<InetAddress>, val ttl: Int)
    private class Slot {
        @Volatile var snapshot: Pair<Long, List<InetAddress>>? = null
    }
    fun peek(host: String): List<InetAddress>? =
        slots[host]?.snapshot?.takeIf { clock() < it.first }?.second
    @Volatile private var slots = ConcurrentHashMap<String, Slot>()

    fun clear() { slots = ConcurrentHashMap() }

    fun resolve(host: String, query: () -> Result?): List<InetAddress> {
        val generation = slots
        val slot = generation.getOrPut(host) { Slot() }
        synchronized(slot) {
            if (generation !== slots) return emptyList()
            val addresses = peek(host) ?: run {
                val result = query()
                val until = clock() + 1000L * (result?.ttl?.coerceIn(0, 600) ?: 10)
                result?.addresses.orEmpty().also { slot.snapshot = until to it }
            }
            return if (generation === slots) addresses else emptyList()
        }
    }

    companion object {
        private fun canonical(s: String) = s.trimEnd('.').lowercase()
        fun parse(host: String, body: CloudFlareDNSResponse): Result? {
            if (body.Status != 0 || body.TC || body.Question.singleOrNull()?.let {
                    it.type == 1 && canonical(it.name) == host
                } != true) return null
            val records = body.Answer.orEmpty()
            if (records.size !in 1..64) return null
            val visited = HashSet<String>()
            var owner = host
            var ttl = 600
            while (visited.add(owner) && visited.size <= 8) {
                val answers = records.filter { canonical(it.name) == owner }
                val aliases = answers.filter { it.type == 5 }
                if (aliases.isEmpty()) {
                    val ips = answers.filter { it.type == 1 }.mapNotNull {
                        val ip = publicV4(it.data) ?: return@mapNotNull null
                        ttl = minOf(ttl, it.TTL)
                        ip
                    }.distinct()
                    return if (ips.isEmpty()) null else Result(ips, ttl)
                }
                val alias = aliases.singleOrNull() ?: return null
                ttl = minOf(ttl, alias.TTL)
                owner = canonical(alias.data)
            }
            return null
        }

        // Never invoke the system resolver on untrusted response text.
        private fun publicV4(s: String): InetAddress? {
            val octets = s.split('.')
            if (octets.size != 4) return null
            val bytes = ByteArray(4)
            for ((i, word) in octets.withIndex()) {
                val n = word.toIntOrNull() ?: return null
                if (n !in 0..255 || n.toString() != word) return null
                bytes[i] = n.toByte()
            }
            val a = bytes[0].toInt() and 255
            val b = bytes[1].toInt() and 255
            if (a == 0 || a >= 224 || (a == 100 && b in 64..127) || (a == 198 && b in 18..19)) return null
            return InetAddress.getByAddress(bytes).takeUnless {
                it.isSiteLocalAddress || it.isLinkLocalAddress || it.isLoopbackAddress
            }
        }
    }
}
