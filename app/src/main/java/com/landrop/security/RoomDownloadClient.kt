package com.landrop.security

import com.landrop.utils.NetworkUtils
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URL

object RoomDownloadClient {
    fun <T> download(
        origin: String,
        resource: String,
        token: String,
        contentKey: String? = null,
        roomId: String = "",
        consume: (InputStream) -> T
    ): T = downloadWithProgress(origin, resource, token, contentKey, roomId, null, consume)

    fun <T> downloadWithProgress(
        origin: String,
        resource: String,
        token: String,
        contentKey: String? = null,
        roomId: String = "",
        onProgress: ((loaded: Long, total: Long) -> Unit)? = null,
        consume: (InputStream) -> T
    ): T {
        val resolvedUrl = RoomResource.resolve(origin, resource)
        val parsed = URL(resolvedUrl)

        // 对按需分享的 offer 文件优先尝试局域网点对点直连，失败自动回退房主中转
        val p2pResponse = if (parsed.path.startsWith("/api/download/offer-")) {
            tryDirectP2p(parsed, token, contentKey)
        } else null

        val response = p2pResponse ?: executeHostDownload(parsed, token, contentKey)
        response.use { resp ->
            if (resp.code !in 200..299) {
                val detail = extractErrorMessage(resp)
                throw IllegalStateException(detail ?: "下载失败（HTTP ${resp.code}）")
            }
            val total = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: 0L
            val encrypted = resp.header("X-WenBox-Encryption")?.equals("v1", true) == true
            val rawStream = checkNotNull(resp.body?.byteStream()) { "响应体为空" }
            val trackedStream: InputStream = if (onProgress != null) {
                ProgressTrackingInputStream(rawStream, total, onProgress)
            } else {
                rawStream
            }
            if (encrypted) {
                check(!contentKey.isNullOrBlank()) { "接收端缺少房间密钥，无法解密下载文件" }
                return ContentCrypto.decryptingStream(trackedStream, contentKey, roomId).use(consume)
            }
            return trackedStream.use(consume)
        }
    }

    private fun executeHostDownload(parsed: URL, token: String, contentKey: String?): Response {
        val client = NetworkUtils.newHttpClient(
            targetHost = parsed.host,
            connectTimeoutMs = 12000L,
            readTimeoutMs = 120000L,
            writeTimeoutMs = 30000L,
            followRedirects = false
        )
        val reqBuilder = Request.Builder()
            .url(parsed)
            .get()
        if (token.isNotBlank()) {
            reqBuilder.header("X-Room-Token", token)
            reqBuilder.header("X-Host-Token", token)
        }
        if (!contentKey.isNullOrBlank()) reqBuilder.header("X-WenBox-Encryption", "v1")
        return client.newCall(reqBuilder.build()).execute()
    }

    private fun tryDirectP2p(parsed: URL, token: String, contentKey: String?): Response? {
        return runCatching {
            val offerId = parsed.path.removePrefix("/api/download/")
            if (!offerId.startsWith("offer-")) return null
            val metaUrl = URL(parsed.protocol, parsed.host, parsed.port, "/api/offers/direct/$offerId")
            val metaClient = NetworkUtils.newHttpClient(
                targetHost = parsed.host,
                connectTimeoutMs = 2500L,
                readTimeoutMs = 3000L,
                writeTimeoutMs = 3000L,
                followRedirects = false
            )
            val metaReq = Request.Builder().url(metaUrl).get().apply {
                if (token.isNotBlank()) {
                    header("X-Room-Token", token)
                    header("X-Host-Token", token)
                }
            }.build()
            val (urls, secret) = metaClient.newCall(metaReq).execute().use { resp ->
                if (resp.code != 200) return null
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr = json.optJSONArray("directUrls") ?: return null
                val sec = json.optString("directSecret", "")
                if (sec.isBlank()) return null
                val list = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { u -> u.isNotBlank() } }
                list to sec
            }
            for (raw in urls) {
                val target = runCatching { URL(raw) }.getOrNull() ?: continue
                if (!target.protocol.equals("http", true)) continue
                val host = target.host.orEmpty()
                if (!NetworkUtils.isPrivateIpv4(host) && !NetworkUtils.isLinkLocalIpv4(host) && host != "127.0.0.1") continue
                val p2pClient = NetworkUtils.newHttpClient(
                    targetHost = host,
                    connectTimeoutMs = 2500L,
                    readTimeoutMs = 120000L,
                    writeTimeoutMs = 30000L,
                    followRedirects = false
                )
                val p2pReq = Request.Builder()
                    .url(target)
                    .get()
                    .header("X-P2P-Secret", secret)
                    .apply { if (!contentKey.isNullOrBlank()) header("X-WenBox-Encryption", "v1") }
                    .build()
                val candidate = runCatching { p2pClient.newCall(p2pReq).execute() }.getOrNull() ?: continue
                if (candidate.code in 200..299) return candidate
                candidate.close()
            }
            null
        }.getOrNull()
    }

    private fun extractErrorMessage(resp: Response): String? {
        val body = runCatching { resp.body?.string().orEmpty().trim() }.getOrDefault("")
        if (body.isNotEmpty()) {
            val parsed = runCatching { JSONObject(body).optString("message").trim() }.getOrDefault("")
            if (parsed.isNotEmpty()) return parsed
        }
        return when (resp.code) {
            401, 403 -> "下载未授权或凭证已过期（HTTP ${resp.code}）"
            404, 410 -> "文件已失效或发送方已取消分享（HTTP ${resp.code}）"
            503, 504 -> "发送方未响应，请确认对方仍保持 WenBox 打开（HTTP ${resp.code}）"
            else -> null
        }
    }

    private class ProgressTrackingInputStream(
        input: InputStream,
        private val total: Long,
        private val onProgress: (loaded: Long, total: Long) -> Unit
    ) : FilterInputStream(input) {
        private var loaded = 0L
        private var lastEmitMs = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                loaded++
                emit(false)
            } else {
                emit(true)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                loaded += n
                emit(false)
            } else if (n < 0) {
                emit(true)
            }
            return n
        }

        private fun emit(force: Boolean) {
            val now = System.currentTimeMillis()
            if (force || now - lastEmitMs >= 120L) {
                lastEmitMs = now
                onProgress(loaded, total)
            }
        }
    }
}
