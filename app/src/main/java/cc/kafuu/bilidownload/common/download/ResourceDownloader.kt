package cc.kafuu.bilidownload.common.download

import cc.kafuu.bilidownload.common.download.DownloadCheckpoint.Companion.storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * 下载一个不可变媒体资源，负责有界重试、候选源轮换、检查点及完整文件交付。
 *
 * - 调用方提供同一 dashId/codecId 的候选地址，最多刷新一次，所有恢复共用重试预算。
 * - 暂停和取消通过调用协程传播；重试等待及响应体读取均可取消。
 * - 本地写入错误直接失败，未完成缓存保留给后续恢复，成品仅在完整校验后可见。
 */
internal class ResourceDownloader(
    private val client: OkHttpClient,
    private val buildRequest: (String) -> Request,
    private val retryPolicy: DownloadRetryPolicy = DownloadRetryPolicy(),
    private val waitBeforeRetry: suspend (Long) -> Unit = { delay(it) }
) {
    /**
     * 完成资源下载；[onProgress] 的两个参数分别为已下载字节数和总字节数（未知为 -1）。
     * [onRetry] 只在恢复阶段传入非 null，不能据此将数据库任务提前置为失败。
     */
    suspend fun download(
        urls: List<String>,
        cache: File,
        output: File,
        refreshUrls: suspend () -> List<String>,
        onProgress: (Long, Long) -> Unit,
        onRetry: (DownloadRetry?) -> Unit
    ) = withContext(Dispatchers.IO) {
        val sources = Sources(urls = urls)
        val checkpoint = DownloadCheckpoint(part = cache)
        var retry = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                // 地址刷新也消耗一次尝试，避免刷新失败与媒体重试形成嵌套无限循环。
                if (sources.needsRefresh) {
                    sources.beginRefresh()
                    sources.replace(urls = refreshUrls())
                }
                onRetry(null)
                transfer(
                    url = sources.current(),
                    cache = cache,
                    checkpoint = checkpoint,
                    useBoundedRange = sources.useBoundedRange,
                    onProgress = onProgress
                )
                currentCoroutineContext().ensureActive()
                publish(cache = cache, output = output)
                onProgress(output.length(), output.length())
                break
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                val failure = classify(error = error)
                val waitMillis =
                    retryPolicy.delayMillis(error = failure, retry = ++retry) ?: throw failure
                onRetry(
                    DownloadRetry(
                        attempt = retry,
                        maxRetries = retryPolicy.maxRetries,
                        failure = failure.failure
                    )
                )
                sources.failed(
                    error = failure,
                    remainingAttempts = retryPolicy.maxRetries - retry + 1
                )
                waitBeforeRetry(waitMillis)
            }
        }
    }

    /** 校验缓存身份后下载资源。有界 Range 逐块推进，整条流完成后才返回。 */
    private suspend fun transfer(
        url: String,
        cache: File,
        checkpoint: DownloadCheckpoint,
        useBoundedRange: Boolean,
        onProgress: (Long, Long) -> Unit
    ) {
        val key = DownloadCheckpoint.sourceKey(url = url)
        var identity = checkpoint.read()
        // 换源缺少强校验标识时从头下载，避免拼接无法确认身份的缓存。
        if (cache.length() > 0 && (identity == null ||
                (identity.sourceKey != key && identity.etag == null))
        ) {
            checkpoint.reset()
            identity = null
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            // 每次从实际写入位置继续，服务器可能只返回所请求区间的一部分。
            val offset = cache.length()
            val rangeEndInclusive = if (useBoundedRange) {
                boundedRangeEnd(offset = offset, total = identity?.total)
            } else null
            val request =
                buildRequest(url).newBuilder().header("Accept-Encoding", "identity").apply {
                    if (rangeEndInclusive != null || offset > 0) {
                        header("Range", "bytes=$offset-${rangeEndInclusive?.toString().orEmpty()}")
                        if (offset > 0) identity?.etag?.let { header("If-Range", it) }
                    }
                }.build()
            // 每块的请求与正文读取共享取消监听，响应通过后才可更新缓存身份。
            val complete = client.newCall(request).consumeResponse { response ->
                val plan = responsePlan(
                    response = response,
                    offset = offset,
                    rangeEndInclusive = rangeEndInclusive,
                    previous = identity,
                    checkpoint = checkpoint
                )
                if (!plan.append) {
                    checkpoint.reset()
                    identity = null
                }
                val nextIdentity = DownloadCheckpoint.Identity(
                    sourceKey = key,
                    etag = plan.etag,
                    total = plan.total
                )
                if (identity != nextIdentity) {
                    checkpoint.write(identity = nextIdentity)
                    identity = nextIdentity
                }
                writeBody(response = response, cache = cache, plan = plan, onProgress = onProgress)
                plan.responseEndExclusive == plan.total
            }
            if (complete) return
        }
    }

    /** 只用已写入资源的总长度约束末块，过期或已到末尾的检查点仍由响应校验处理。 */
    private fun boundedRangeEnd(offset: Long, total: Long?): Long {
        val limit = if (total != null && offset > 0 && offset < total) total - 1 else Long.MAX_VALUE
        return offset + minOf(RANGE_CHUNK_BYTES - 1, limit - offset)
    }

    /**
     * 在写入正文前验证 HTTP 状态、范围、编码和资源版本，避免错误响应污染已落盘的前缀。
     *
     * 服务端错误包含未注册的 5xx，统一交给上层共享重试预算决定换源或终止；
     * 此处只描述失败，不自行重试或刷新地址，避免形成绕过取消与次数上限的嵌套循环。
     */
    private fun responsePlan(
        response: Response,
        offset: Long,
        rangeEndInclusive: Long?,
        previous: DownloadCheckpoint.Identity?,
        checkpoint: DownloadCheckpoint
    ): ResponsePlan {
        if (response.code() == 416 && offset > 0) {
            checkpoint.reset()
            throw invalidResponse()
        }
        if (response.code() != 200 && response.code() != 206) {
            throw ResourceDownloadException(
                failure = DownloadFailure(
                    kind = DownloadFailure.Kind.HTTP,
                    httpCode = response.code()
                ),
                // 不能只枚举常见 5xx：CDN 的非标准状态同样需要有界换源，错误正文不能成为媒体。
                retryable = response.code() in 500..599 || response.code() in RETRYABLE_HTTP_CODES,
                retryAfterMillis = DownloadRetryPolicy.retryAfterMillis(value = response.header("Retry-After"))
            )
        }
        val body = response.body() ?: throw invalidResponse()
        val encoding = response.header("Content-Encoding")
        val hasUnsupportedEncoding =
            encoding != null && !encoding.equals("identity", ignoreCase = true)
        if (hasUnsupportedEncoding) throw invalidResponse()
        val etag = DownloadCheckpoint.strongEtag(value = response.header("ETag"))
        val contentLength = body.contentLength()
        if (response.code() == 200) return ResponsePlan(
            append = false,
            offset = 0,
            responseEndExclusive = contentLength,
            total = contentLength,
            etag = etag
        )

        // 206 必须明确对应请求偏移及总长度，不能仅依据状态码追加。
        val range = CONTENT_RANGE.matchEntire(response.header("Content-Range").orEmpty())
        val start = range?.groupValues?.get(1)?.toLongOrNull()
        val end = range?.groupValues?.get(2)?.toLongOrNull()
        val total = range?.groupValues?.get(3)?.toLongOrNull()
        if (start != offset || end == null || total == null || end < offset || end >= total ||
            end > (rangeEndInclusive ?: Long.MAX_VALUE) ||
            (contentLength >= 0 && contentLength != end - offset + 1)
        ) {
            checkpoint.reset()
            throw invalidResponse()
        }
        if (offset > 0 && previous != null &&
            ((previous.total >= 0 && previous.total != total) ||
                (previous.etag != null && previous.etag != etag))
        ) {
            checkpoint.reset()
            throw invalidResponse()
        }
        return ResponsePlan(
            append = offset > 0,
            offset = offset,
            responseEndExclusive = end + 1,
            total = total,
            etag = etag
        )
    }

    /** 流式写入并检查本次响应长度；读取异常保留前缀，磁盘错误不进入网络恢复。 */
    private suspend fun writeBody(
        response: Response,
        cache: File,
        plan: ResponsePlan,
        onProgress: (Long, Long) -> Unit
    ) {
        val file = storage { RandomAccessFile(cache, "rw") }
        try {
            // 完整响应可能代表资源已变更，从文件头写入，避免混入旧缓存。
            storage {
                if (!plan.append) file.setLength(0)
                file.seek(plan.offset)
            }
            var downloaded = plan.offset
            onProgress(downloaded, plan.total)
            val input = response.body()?.byteStream() ?: throw invalidResponse()
            val buffer = ByteArray(BUFFER_SIZE)
            val responseEnd = plan.responseEndExclusive
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count == -1) break
                // 正文超出声明范围时回退到本次写入前的位置，保留已验证的历史前缀。
                if (responseEnd >= 0 && count > responseEnd - downloaded) {
                    storage { file.setLength(plan.offset) }
                    throw invalidResponse()
                }
                storage { file.write(buffer, 0, count) }
                downloaded += count
                onProgress(downloaded, plan.total)
            }
            // 未知长度只能以正常 EOF 为边界；空文件永远不能作为可用媒体交付。
            if (downloaded == 0L || (responseEnd >= 0 && downloaded != responseEnd)) {
                throw invalidResponse()
            }
        } finally {
            storage { file.close() }
        }
    }

    /** 使用同目录暂存文件完成跨文件系统复制，失败时保留缓存且不暴露半截成品。 */
    private suspend fun publish(cache: File, output: File) {
        storage {
            output.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) throw IOException() }
        }
        if (storage { cache.renameTo(output) }) return
        val staging = File(output.path + ".downloading")
        try {
            storage {
                cache.inputStream().use { input ->
                    staging.outputStream().use { out ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                        }
                    }
                }
                if (!staging.renameTo(output)) throw IOException()
                cache.delete()
            }
        } finally {
            staging.delete()
        }
    }

    private fun classify(error: IOException): ResourceDownloadException =
        error as? ResourceDownloadException ?: ResourceDownloadException(
            failure = DownloadFailure(kind = DownloadFailure.Kind.NETWORK),
            retryable = error !is SSLHandshakeException && error !is SSLPeerUnverifiedException
        )

    private fun invalidResponse() = ResourceDownloadException(
        failure = DownloadFailure(kind = DownloadFailure.Kind.INVALID_RESPONSE), retryable = true
    )

    /** 单次响应的结束偏移与完整流长度。两者均为 -1 时表示长度未知的完整响应。 */
    private data class ResponsePlan(
        val append: Boolean,
        val offset: Long,
        val responseEndExclusive: Long,
        val total: Long,
        val etag: String?
    )

    /** 记录候选位置及各源的下载方式，协调同源重试、切源和一次地址刷新。 */
    private class Sources(urls: List<String>) {
        private var candidates = urls.distinct()
        private val boundedRangeUrls = mutableSetOf<String>()
        private var index = 0
        private var failures = 0
        private var refreshed = false
        var needsRefresh = false
            private set
        val useBoundedRange: Boolean
            get() = candidates.getOrNull(index) in boundedRangeUrls

        /** 空候选集合是明确的资源不可用，不能在恢复循环内空转。 */
        fun current(): String =
            candidates.getOrNull(index = index) ?: throw ResourceDownloadException(
                failure = DownloadFailure(kind = DownloadFailure.Kind.SOURCE_UNAVAILABLE)
            )

        /** 剩余次数包含即将发出的请求。先给后续候选和首次刷新各留一次，再尝试同源分块。 */
        fun failed(error: ResourceDownloadException, remainingAttempts: Int) {
            val url = candidates.getOrNull(index)
            val remainingSources = candidates.size - index - 1
            val reservedAttempts = remainingSources + if (refreshed) 0 else 1
            val canSwitchToBoundedRange = error.failure.kind == DownloadFailure.Kind.HTTP &&
                error.failure.httpCode in RANGE_FALLBACK_HTTP_CODES &&
                remainingAttempts > reservedAttempts
            if (canSwitchToBoundedRange && url != null && boundedRangeUrls.add(url)) {
                failures = 0
                return
            }
            if (++failures < 2 && error.failure.kind in setOf(
                    DownloadFailure.Kind.NETWORK, DownloadFailure.Kind.INVALID_RESPONSE
                )
            ) return
            failures = 0
            index++
            if (index < candidates.size) return
            index = 0
            needsRefresh = !refreshed
            // 刷新失败也不得重新安排第二次刷新。
            refreshed = true
        }

        /** 调用外部刷新前消费标记，即使刷新抛出异常也不得再次请求刷新。 */
        fun beginRefresh() {
            needsRefresh = false
        }

        /** 接受已完成身份匹配的新候选，继续共享原恢复预算。 */
        fun replace(urls: List<String>) {
            needsRefresh = false
            candidates = urls.distinct()
            index = 0
        }
    }

    companion object {
        private const val BUFFER_SIZE = 128 * 1024
        private const val RANGE_CHUNK_BYTES = 4L * 1024 * 1024
        private val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
        private val RETRYABLE_HTTP_CODES = setOf(403, 404, 408, 429)
        private val RANGE_FALLBACK_HTTP_CODES = setOf(403, 567)
    }
}
