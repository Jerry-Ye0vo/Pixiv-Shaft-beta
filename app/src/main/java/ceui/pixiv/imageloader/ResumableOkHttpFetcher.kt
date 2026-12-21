package ceui.pixiv.imageloader

import android.content.Context
import ceui.lisa.activities.Shaft
import ceui.lisa.http.ImageHostManager
import ceui.lisa.http.PixivHeaders
import ceui.lisa.utils.Params
import ceui.pixiv.cache.OriginalImageCacheManager
import ceui.pixiv.download.StageStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 原图断点续传加载器：基于原生 OkHttp 支持 Range 请求头与 .part 临时文件追加写入，
 * 完成后原子提交至原图专属缓存目录。
 */
class ResumableOkHttpFetcher(
    private val clientProvider: () -> OkHttpClient = {
        val app = Shaft.getContext() as Shaft
        // Retain the page download client's H1.1 and interceptor policy after sharing its source.
        originalClient(app.okHttpClient, app.downloadProgress)
    },
    private val contextProvider: () -> Context = { Shaft.getContext() },
    private val cacheDirProvider: () -> File = { OriginalImageCacheManager.getCacheDir(contextProvider()) },
    private val stagingDirProvider: () -> File = { OriginalImageCacheManager.getStagingDir(contextProvider()) },
    private val legacyStagingDirProvider: () -> File? = { null },
) : ImageFetcher {

    companion object : ImageFetcher {
        private var source: OkHttpClient? = null
        private var derived: OkHttpClient? = null

        @Synchronized
        private fun originalClient(base: OkHttpClient, tracker: ceui.pixiv.progress.ProgressTracker): OkHttpClient {
            if (source !== base) {
                derived = ceui.lisa.core.Manager.buildDownloadOkHttpClient(base, tracker)
                source = base
            }
            return checkNotNull(derived)
        }

        private val defaultInstance = ResumableOkHttpFetcher(
            legacyStagingDirProvider = { File(Shaft.getContext().cacheDir, StageStore.STAGE_DIR_NAME) },
        )

        private val queued by lazy {
            OriginalTransferQueue(
                ceui.pixiv.download.queue.ContentQueueRuntime.get(Shaft.getContext()),
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO),
                defaultInstance,
                { OriginalImageCacheManager.find(Shaft.getContext(), it) },
                { OriginalImageCacheManager.pin(OriginalImageCacheManager.getCacheDir(Shaft.getContext()),
                    OriginalImageCacheManager.getStagingDir(Shaft.getContext()), it) },
                { Shaft.sSettings.maxConcurrentDownloads },
                { error, saving -> GlideImageFetcher.isReadTimeout(error) &&
                    (Shaft.sSettings.isImageLoadRetryOnStall || (saving && Shaft.sSettings.isImageReadTimeoutLowered)) },
            )
        }

        suspend fun acquire(url: String, onProgress: (Int) -> Unit, saving: Boolean = false): OriginalFileLease =
            queued.acquire(url, onProgress, saving)

        override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
            // The caller may be Main: cache-pin release also shares a lock with IO eviction.
            acquire(url, onProgress).use { it.file }
        }
    }

    // 调用方是 ImageTaskRegistry.scope（Main.immediate）：从查缓存、读 .part / manifest 起就全在 IO 上做。
    override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        try {
            attempt(url, onProgress)
        } catch (_: InvalidPartial) {
            // Retry once inside the same queue lease, after closing the rejected response.
            currentCoroutineContext().ensureActive()
            attempt(url, onProgress)
        }
    }

    private class InvalidPartial : IOException("Inconsistent range response")

    private suspend fun attempt(url: String, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val cacheDir = cacheDirProvider()
        val cached = OriginalImageCacheManager.find(cacheDir, url)
        if (cached != null) {
            Timber.d("[ResumableFetcher] cache hit url=${url.substringAfterLast('/')}")
            return@withContext cached
        }

        val stagingDir = stagingDirProvider()
        if (!stagingDir.exists()) {
            stagingDir.mkdirs()
        }

        val key = StageStore.keyForUrl(url)
        val partFile = StageStore.partFile(stagingDir, key)
        val metaFile = StageStore.metaFile(stagingDir, key)

        adoptLegacyStage(url, stagingDir, legacyStagingDirProvider())
        var existingLen = if (partFile.isFile) partFile.length() else 0L
        var manifest = if (existingLen > 0) StageStore.readManifest(metaFile) else null

        if (manifest != null && (manifest.url != url || (manifest.total > 0 && existingLen > manifest.total))) {
            Timber.w("[ResumableFetcher] stage overshoot existing=$existingLen total=${manifest.total}, reset")
            StageStore.clear(stagingDir, key)
            existingLen = 0L
            manifest = null
        }

        if (manifest != null && manifest.url == url && manifest.total > 0 && existingLen == manifest.total) {
            return@withContext OriginalImageCacheManager.commit(cacheDir, stagingDir, url, partFile)
        }

        val networkUrl = ImageHostManager.rewrite(url)
        val pixivHeaders = PixivHeaders()

        val reqBuilder = Request.Builder()
            .url(networkUrl)
            .header("Accept-Encoding", "identity")
            .header(Params.MAP_KEY_SMALL, Params.IMAGE_REFERER)
            .header(Params.USER_AGENT, Params.PHONE_MODEL)
            .header("x-client-time", pixivHeaders.xClientTime)
            .header("x-client-hash", pixivHeaders.xClientHash)

        if (existingLen > 0) {
            reqBuilder.header("Range", "bytes=$existingLen-")
            if (manifest != null && manifest.validator != null && !manifest.validator.startsWith("W/", true) &&
                (manifest.validatorType == StageStore.VALIDATOR_ETAG ||
                        manifest.validatorType == StageStore.VALIDATOR_LASTMOD)
            ) {
                reqBuilder.header("If-Range", manifest.validator)
            }
        }

        val request = reqBuilder.build()
        val client = clientProvider()

        val call = client.newCall(request)
        // Interruption alone need not unblock a platform socket read. Close the actual call as soon
        // as the owning transfer is cancelled; its queue lease still waits for this worker to exit.
        val stopping = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        var response: Response? = null
        try {
            response = runInterruptible { call.execute() }
            val code = response.code
            if (!response.isSuccessful && code != 416) {
                throw ImageHttpException(code, "HTTP $code ${response.message}")
            }

            val body = response.body
            val contentLength = body?.contentLength() ?: -1L
            val contentRange = response.header("Content-Range")

            val decision = StageStore.decideWrite(code, contentRange, contentLength, existingLen)
            if (code == 206 || code == 416) {
                val validator = when (manifest?.validatorType) {
                    StageStore.VALIDATOR_ETAG -> response.header("ETag")
                    StageStore.VALIDATOR_LASTMOD -> response.header("Last-Modified")
                    else -> null
                }
                if (decision.mode == StageStore.WriteMode.ABORT ||
                    (validator != null && validator != manifest?.validator) ||
                    (manifest != null && manifest.total > 0 && manifest.total != decision.total) ||
                    response.header("Content-Encoding")?.equals("identity", true) == false) {
                    StageStore.clear(stagingDir, key)
                    if (existingLen > 0) throw InvalidPartial()
                    throw IOException("Invalid partial response")
                }
            }
            Timber.d(
                "[ResumableFetcher] url=${url.substringAfterLast('/')} code=$code mode=${decision.mode} start=${decision.startOffset} total=${decision.total}"
            )

            when (decision.mode) {
                StageStore.WriteMode.ABORT -> {
                    StageStore.clear(stagingDir, key)
                    throw IOException("Resume aborted (code=$code), restart fresh")
                }

                StageStore.WriteMode.ALREADY_COMPLETE -> {
                    response.close()
                    OriginalImageCacheManager.commit(cacheDir, stagingDir, url, partFile)
                }

                StageStore.WriteMode.FRESH, StageStore.WriteMode.APPEND -> {
                    val responseBody = body ?: throw IOException("Empty response body")
                    // A fresh body invalidates all previous bytes before we publish its new validator.
                    if (decision.mode == StageStore.WriteMode.FRESH && existingLen > 0) {
                        StageStore.clear(stagingDir, key)
                    }
                    StageStore.writeManifest(
                        metaFile,
                        StageStore.buildManifest(
                            url,
                            response.header("ETag"),
                            response.header("Last-Modified"),
                            decision.total
                        )
                    )

                    val append = decision.mode == StageStore.WriteMode.APPEND
                    var written = if (append) decision.startOffset else 0L
                    val total = decision.total
                    var lastReportedPercent = -1

                    if (total > 0 && written > 0) {
                        lastReportedPercent = ((written * 100) / total).toInt().coerceIn(0, 99)
                        onProgress(lastReportedPercent)
                    }

                    val inputStream = responseBody.byteStream()
                    val outputStream = FileOutputStream(partFile, append)

                    try {
                        runInterruptible {
                            val buffer = ByteArray(16384)
                            var bytesRead: Int
                            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                                outputStream.write(buffer, 0, bytesRead)
                                written += bytesRead
                                if (total > 0) {
                                    val percent = ((written * 100) / total).toInt().coerceIn(0, 99)
                                    if (percent != lastReportedPercent) {
                                        lastReportedPercent = percent
                                        onProgress(percent)
                                    }
                                }
                            }
                            outputStream.flush()
                        }
                    } finally {
                        runCatching { outputStream.close() }
                        runCatching { inputStream.close() }
                    }

                    if (decision.total >= 0) {
                        val stagedLen = partFile.length()
                        if (stagedLen != decision.total) {
                            StageStore.clear(stagingDir, key)
                            throw IOException("Stage length mismatch: stagedLen=$stagedLen != expected=${decision.total}")
                        }
                    }

                    OriginalImageCacheManager.commit(cacheDir, stagingDir, url, partFile)
                }
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (error: Exception) {
            // The cancellation watcher can surface SocketException rather than CE from OkHttp.
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            stopping.cancel()
            response?.close()
        }
    }
    /** Copy only validated old network partials; the original journal is retained until output succeeds. */
    internal fun adoptLegacyStage(url: String, destination: File, legacy: File?) {
        if (legacy == null || legacy.absolutePath == destination.absolutePath) return
        val key = StageStore.keyForUrl(url)
        val target = StageStore.partFile(destination, key)
        if (target.exists()) return
        val source = StageStore.partFile(legacy, key)
        val manifest = StageStore.readManifest(StageStore.metaFile(legacy, key)) ?: return
        if (manifest.url != url || !source.isFile || source.length() <= 0 ||
            (manifest.total >= 0 && source.length() > manifest.total)) return
        val temporary = File(destination, "$key.adopting")
        try {
            source.copyTo(temporary, overwrite = true)
            if (!temporary.renameTo(target)) throw IOException("Cannot adopt old image stage")
            StageStore.writeManifest(StageStore.metaFile(destination, key), manifest)
            if (StageStore.readManifest(StageStore.metaFile(destination, key)) != manifest) {
                StageStore.clear(destination, key)
            }
        } catch (error: Exception) {
            temporary.delete()
            StageStore.clear(destination, key)
            Timber.tag("ContentQueue").w(error, "Old image stage kept for retry")
        }
    }

}


/** Typed status retained for external providers that retire deleted/private artwork on 4xx. */
class ImageHttpException(val statusCode: Int, message: String) : IOException(message)
