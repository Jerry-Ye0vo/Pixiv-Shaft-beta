package ceui.lisa.http

import ceui.lisa.activities.Shaft
import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException

/** Only used for official direct routes. Custom image proxies keep platform DNS and TLS. */
class HttpDns private constructor() : Dns {
    private val cache = DohCache()
    private val refresh = java.util.concurrent.Executors.newFixedThreadPool(2)
    private val refreshing = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    // A Cronet request must not wait for a separate HTTP handshake before it starts.
    fun route(host: String, warm: Boolean): String {
        if (!secure()) return CronetInterceptor.CF_IP_PRIMARY
        val result = cache.peek(host)
        if (result == null && warm && refreshing.putIfAbsent(host, true) == null) {
            refresh.execute {
                try { if (secure()) lookup(host) } finally { refreshing.remove(host) }
            }
        }
        return result?.firstOrNull()?.hostAddress ?: CronetInterceptor.CF_IP_PRIMARY
    }
    private val endpoints = listOf(CloudFlareDNSService.CLOUDFLARE_DOH_POINT, CloudFlareDNSService.DNSSB_DOH_POINT)

    @Throws(UnknownHostException::class)
    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.lowercase()
        if (host !in API && host !in IMAGES) return Dns.SYSTEM.lookup(hostname)
        if (secure()) {
            val ips = cache.resolve(host) {
                endpoints.firstNotNullOfOrNull { endpoint ->
                    if (!secure()) return@firstNotNullOfOrNull null
                    try {
                        val response = CloudFlareDNSService(endpoint).query(host).execute()
                        response.errorBody()?.close()
                        response.body()?.let { DohCache.parse(host, it) }
                    } catch (_: Exception) { null }
                }
            }
            if (ips.isNotEmpty() && secure()) return ips
        }
        if (!secure()) {
            try { return Dns.SYSTEM.lookup(hostname) } catch (_: UnknownHostException) { }
        }
        return (if (host in IMAGES) IMAGE_FALLBACK else API_FALLBACK).map { InetAddress.getByName(it) }
    }

    companion object {
        private val API = setOf("app-api.pixiv.net", "oauth.secure.pixiv.net", "www.pixiv.net")
        private val IMAGES = setOf("i.pximg.net", "i-cf.pximg.net", "s.pximg.net")
        private val IMAGE_FALLBACK = listOf("210.140.139.134", "210.140.139.133", "210.140.139.131")
        private val API_FALLBACK = listOf(CronetInterceptor.CF_IP_PRIMARY, CronetInterceptor.CF_IP_SECONDARY)
        private fun secure() = Shaft.sSettings?.isUseSecureDns == true
        private val instance = HttpDns()
        @JvmStatic fun getInstance(): HttpDns = instance
        @JvmStatic fun invalidate() {
            instance.cache.clear()
        }
    }
}
