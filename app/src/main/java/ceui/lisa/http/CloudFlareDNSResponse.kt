package ceui.lisa.http

@androidx.annotation.Keep
data class CloudFlareDNSResponse(
    val AD: Boolean,
    val Answer: List<DNSAnswer>,
    val CD: Boolean,
    val Question: List<DNSQuestion>,
    val RA: Boolean,
    val RD: Boolean,
    val Status: Int,
    val TC: Boolean
) {
    @androidx.annotation.Keep
    data class DNSAnswer(
        val TTL: Int,
        val `data`: String,
        val name: String,
        val type: Int
    )

    @androidx.annotation.Keep
    data class DNSQuestion(
        val name: String,
        val type: Int
    )
}
