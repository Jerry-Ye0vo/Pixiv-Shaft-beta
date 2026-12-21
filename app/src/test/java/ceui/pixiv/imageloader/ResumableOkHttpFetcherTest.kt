package ceui.pixiv.imageloader

import ceui.pixiv.download.StageStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ResumableOkHttpFetcherTest {

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var stagingDir: File
    private val client = OkHttpClient.Builder()
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    private val payload = ByteArray(1000) { (it % 251).toByte() }
    private val etag = "\"v1-orig\""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = File.createTempFile("cache_test_", "_d").apply { delete(); mkdirs() }
        stagingDir = File.createTempFile("staging_test_", "_d").apply { delete(); mkdirs() }
    }

    @Test fun changedValidatorRestartsOnceWithoutMixingFiles() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        StageStore.partFile(stagingDir, key).writeBytes(ByteArray(500))
        StageStore.writeManifest(StageStore.metaFile(stagingDir, key), StageStore.buildManifest(url, etag, null, 1000))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 500-999/1000")
            .setHeader("ETag", "different").setBody(Buffer().write(ByteArray(500))))
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        assertArrayEquals(payload, testFetcher().fetch(url) {}.readBytes())
        val partial = server.takeRequest()
        assertEquals("identity", partial.getHeader("Accept-Encoding"))
        assertEquals("bytes=500-", partial.getHeader("Range"))
        assertEquals(null, server.takeRequest().getHeader("Range"))
    }

    @After
    fun tearDown() {
        server.shutdown()
        cacheDir.listFiles()?.forEach { it.delete() }
        cacheDir.delete()
        stagingDir.listFiles()?.forEach { it.delete() }
        stagingDir.delete()
    }

    private fun testFetcher(): ResumableOkHttpFetcher = ResumableOkHttpFetcher(
        clientProvider = { client },
        contextProvider = { error("Context not expected in unit test") },
        cacheDirProvider = { cacheDir },
        stagingDirProvider = { stagingDir },
    )

    private fun testUrl(): String = server.url("/img-original/img/2026/01/01/00/00/00/12345_p0.jpg").toString()
    @Test fun `queued source preserves HTTP status for Muzei invalid artwork handling`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        try { testFetcher().fetch(testUrl()) {}; org.junit.Assert.fail("404 must fail") }
        catch (error: ImageHttpException) { assertEquals(404, error.statusCode) }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `fresh download from scratch commits completed file`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Length", payload.size)
                    .setBody(Buffer().write(payload))
            }
        }

        val progressList = mutableListOf<Int>()
        val fetcher = testFetcher()
        val file = fetcher.fetch(testUrl()) { progressList.add(it) }

        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
        assertTrue(progressList.isNotEmpty())
        assertEquals(emptyList<File>(), stagingDir.listFiles()?.toList() ?: emptyList<File>())
    }

    @Test
    fun `resumes from partial file when server responds 206`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        val half = 500
        FileOutputStream(partFile).use { it.write(payload, 0, half) }
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, etag, null, 1000L))

        var requestedRange: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestedRange = request.getHeader("Range")
                val tail = payload.copyOfRange(half, payload.size)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", etag)
                    .setHeader("Content-Range", "bytes 500-999/1000")
                    .setHeader("Content-Length", tail.size)
                    .setBody(Buffer().write(tail))
            }
        }

        val progressList = mutableListOf<Int>()
        val fetcher = testFetcher()
        val file = fetcher.fetch(url) { progressList.add(it) }

        assertEquals("bytes=500-", requestedRange)
        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
        assertTrue(progressList.any { it >= 50 })
    }

    @Test
    fun `completes directly when server returns 416 with matching total`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        FileOutputStream(partFile).use { it.write(payload) }
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, etag, null, -1L))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(416)
                    .setHeader("Content-Range", "bytes */1000")
            }
        }

        val fetcher = testFetcher()
        val file = fetcher.fetch(url) {}

        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
    }

    @Test
    fun `restarts fresh when server ignores range and returns 200`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        FileOutputStream(partFile).use { it.write(ByteArray(300) { 0xFF.toByte() }) }
        StageStore.writeManifest(metaFile, StageStore.buildManifest(url, etag, null, 1000L))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("ETag", "\"v2-new\"")
                    .setHeader("Content-Length", payload.size)
                    .setBody(Buffer().write(payload))
            }
        }

        val fetcher = testFetcher()
        val file = fetcher.fetch(url) {}

        assertTrue(file.exists())
        assertEquals(1000L, file.length())
        assertArrayEquals(payload, file.readBytes())
    }

    @Test
    fun `read timeout retains partial bytes for subsequent resume`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val partialBuffer = Buffer().write(payload, 0, 400)
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", payload.size)
                    .setBody(partialBuffer)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            }
        }

        val fetcher = testFetcher()
        var failed = false
        try {
            fetcher.fetch(url) {}
        } catch (e: IOException) {
            failed = true
        }

        assertTrue(failed)
        assertTrue(partFile.exists())
        assertTrue(partFile.length() in 1..400)
    }
    @Test fun `validated legacy partial is adopted with its validator and original recovery file intact`() = runTest {
        val legacy = File.createTempFile("legacy-stage-", "dir").apply { delete(); mkdirs() }
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        val oldPart = StageStore.partFile(legacy, key).apply { writeBytes(payload.copyOfRange(0, 500)) }
        StageStore.writeManifest(StageStore.metaFile(legacy, key), StageStore.buildManifest(url, etag, null, 1000))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 500-999/1000")
            .setHeader("ETag", etag).setBody(Buffer().write(payload.copyOfRange(500,1000))))
        try {
            val fetcher = ResumableOkHttpFetcher(clientProvider = { client },
                cacheDirProvider = { cacheDir }, stagingDirProvider = { stagingDir },
                legacyStagingDirProvider = { legacy })
            val result = fetcher.fetch(url) {}
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("bytes=500-", request.getHeader("Range"))
            assertEquals(etag, request.getHeader("If-Range"))
            assertArrayEquals(payload, result.readBytes())
            assertTrue(oldPart.exists()) // old queue can still recover if import or copy is interrupted
        } finally { legacy.deleteRecursively() }
    }

    @Test fun `legacy stage for a different exact URL is never adopted`() {
        val legacy = File.createTempFile("legacy-stage-", "dir").apply { delete(); mkdirs() }
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        try {
            StageStore.partFile(legacy, key).writeBytes(payload)
            StageStore.writeManifest(StageStore.metaFile(legacy, key), StageStore.buildManifest(url + "?other", etag, null, 1000))
            testFetcher().adoptLegacyStage(url, stagingDir, legacy)
            assertFalse(StageStore.partFile(stagingDir, key).exists())
        } finally { legacy.deleteRecursively() }
    }

    @Test fun `complete validated stage commits offline without another HTTP request`() = runTest {
        val url = testUrl()
        val key = StageStore.keyForUrl(url)
        StageStore.partFile(stagingDir, key).writeBytes(payload)
        StageStore.writeManifest(StageStore.metaFile(stagingDir, key), StageStore.buildManifest(url, etag, null, 1000))
        val result = testFetcher().fetch(url) {}
        assertArrayEquals(payload, result.readBytes())
        assertEquals(0, server.requestCount)
    }

}

