package com.landrop.security

import com.landrop.utils.NetworkUtils
import okhttp3.Request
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
    ): T {
        val resolvedUrl = RoomResource.resolve(origin, resource)
        val parsed = URL(resolvedUrl)
        val client = NetworkUtils.newHttpClient(
            targetHost = parsed.host,
            connectTimeoutMs = 8000L,
            readTimeoutMs = 30000L,
            writeTimeoutMs = 15000L,
            followRedirects = false
        )
        val reqBuilder = Request.Builder()
            .url(parsed)
            .get()
        if (token.isNotBlank()) reqBuilder.header("X-Room-Token", token)
        if (!contentKey.isNullOrBlank()) reqBuilder.header("X-WenBox-Encryption", "v1")

        client.newCall(reqBuilder.build()).execute().use { response ->
            check(response.code in 200..299) { "下载失败（HTTP ${response.code}）" }
            val encrypted = response.header("X-WenBox-Encryption")?.equals("v1", true) == true
            val stream = checkNotNull(response.body?.byteStream()) { "响应体为空" }
            if (encrypted) {
                check(!contentKey.isNullOrBlank()) { "接收端缺少房间密钥，无法解密下载文件" }
                return ContentCrypto.decryptingStream(stream, contentKey, roomId).use(consume)
            }
            return stream.use(consume)
        }
    }
}
