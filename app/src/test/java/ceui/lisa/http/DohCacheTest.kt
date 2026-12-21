package ceui.lisa.http

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class DohCacheTest {
    private val host = "i.pximg.net"
    private fun answer(ip: String, owner: String = host, type: Int = 1, ttl: Int = 60) =
        CloudFlareDNSResponse.DNSAnswer(ttl, ip, owner, type)
    private fun packet(vararg answers: CloudFlareDNSResponse.DNSAnswer) =
        CloudFlareDNSResponse(false, answers.toList(), false,
            listOf(CloudFlareDNSResponse.DNSQuestion(host, 1)), true, true, 0, false)

    @Test fun validateNamesAndAddresses() {
        for (s in listOf("localhost", "0.0.0.0", "127.0.0.1", "10.0.0.1", "192.168.1.1",
            "169.254.0.1", "1.2.3.400", "100.64.1.1", "224.0.0.1", "1.2.3")) {
            assertNull(s, DohCache.parse(host, packet(answer(s))))
        }
        assertNull(DohCache.parse(host, packet(answer("1.1.1.1", "unrelated.org"))))
        assertNull(DohCache.parse(host, packet(answer("1.1.1.1")).copy(Status = 3)))
        assertNull(DohCache.parse(host, packet(answer("1.1.1.1")).copy(TC = true)))
        val result = DohCache.parse(host, packet(answer("edge.example.", type = 5, ttl = 5),
            answer("1.1.1.1", "edge.example"), answer("1.1.1.1", "edge.example")))!!
        assertEquals(5, result.ttl)
        assertEquals(1, result.addresses.size)
    }

    @Test fun concurrentLookupsCoalesceAndExpire() {
        var now = 0L
        val cache = DohCache { now }
        val calls = AtomicInteger()
        val pool = Executors.newFixedThreadPool(6)
        val query = { calls.incrementAndGet(); DohCache.parse(host, packet(answer("1.1.1.1"))) }
        try {
            List(20) { pool.submit { cache.resolve(host, query) } }.forEach { it.get() }
            assertEquals(1, calls.get())
            now = 60_000L
            cache.resolve(host, query)
            assertEquals(2, calls.get())
            cache.clear()
            assertTrue(cache.resolve(host) { cache.clear(); query() }.isEmpty())
            assertNull(cache.peek(host))
        } finally { pool.shutdownNow() }
    }
}
