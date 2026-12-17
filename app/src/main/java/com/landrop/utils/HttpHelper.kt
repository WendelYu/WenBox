package com.landrop.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.InputStream
import java.net.URL
import java.net.URLEncoder

object HttpHelper {

    private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
    private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()
    private val KEY_EXCHANGE_PATHS = setOf("/api/room/join", "/api/room/create", "/api/room/status")

    suspend fun postJson(
        urlStr: String,
        json: JSONObject,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val url = URL(urlStr)
        val exchange = if (url.path in KEY_EXCHANGE_PATHS) com.landrop.security.KeyExchange() else null
        val client = NetworkUtils.newHttpClient(
            targetHost = url.host,
            connectTimeoutMs = 6000L,
            readTimeoutMs = 6000L,
            writeTimeoutMs = 6000L
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .post(json.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json; charset=UTF-8")
        exchange?.let { reqBuilder.header("X-WenBox-Key", it.publicKey) }
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val bodyText = resp.body?.string().orEmpty()
            Pair(code, if (exchange != null && code in 200..299) exchange.open(JSONObject(bodyText)).toString() else bodyText)
        }
    }

    suspend fun getJson(
        urlStr: String,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val url = URL(urlStr)
        val exchange = if (url.path in KEY_EXCHANGE_PATHS) com.landrop.security.KeyExchange() else null
        val client = NetworkUtils.newHttpClient(
            targetHost = url.host,
            connectTimeoutMs = 6000L,
            readTimeoutMs = 6000L,
            writeTimeoutMs = 6000L
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
        exchange?.let { reqBuilder.header("X-WenBox-Key", it.publicKey) }
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val bodyText = resp.body?.string().orEmpty()
            Pair(code, if (exchange != null && code in 200..299) exchange.open(JSONObject(bodyText)).toString() else bodyText)
        }
    }

    suspend fun uploadEncryptedFile(
        urlStr: String,
        fileName: String,
        inputStream: InputStream,
        plainSize: Long,
        contentKey: String,
        roomId: String,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val url = URL(urlStr)
        val exchange = if (url.path in KEY_EXCHANGE_PATHS) com.landrop.security.KeyExchange() else null
        val client = NetworkUtils.newHttpClient(
            targetHost = url.host,
            connectTimeoutMs = 15000L,
            readTimeoutMs = 120000L,
            writeTimeoutMs = 120000L
        )
        val encryptedLen = com.landrop.security.ContentCrypto.encryptedLength(plainSize)
        val body = object : RequestBody() {
            override fun contentType() = OCTET_MEDIA_TYPE
            override fun contentLength() = encryptedLen
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                com.landrop.security.ContentCrypto.encryptTo(inputStream, sink.outputStream(), contentKey, roomId)
                sink.flush()
            }
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body)
            .header("X-File-Name", URLEncoder.encode(fileName, "UTF-8"))
            .header("X-WenBox-Encryption", "v1")
        exchange?.let { reqBuilder.header("X-WenBox-Key", it.publicKey) }
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val bodyText = resp.body?.string().orEmpty()
            Pair(code, if (exchange != null && code in 200..299) exchange.open(JSONObject(bodyText)).toString() else bodyText)
        }
    }

    suspend fun uploadFile(
        urlStr: String,
        fileName: String,
        inputStream: InputStream,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val boundary = "===WenBoxBoundary${System.currentTimeMillis()}==="
        val lineEnd = "\r\n"
        val twoHyphens = "--"
        val url = URL(urlStr)
        val exchange = if (url.path in KEY_EXCHANGE_PATHS) com.landrop.security.KeyExchange() else null
        val client = NetworkUtils.newHttpClient(
            targetHost = url.host,
            connectTimeoutMs = 15000L,
            readTimeoutMs = 60000L,
            writeTimeoutMs = 120000L
        )
        val multipartMediaType = "multipart/form-data; boundary=$boundary; charset=UTF-8".toMediaType()
        val body = object : RequestBody() {
            override fun contentType() = multipartMediaType
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                val out = sink.outputStream()
                out.write((twoHyphens + boundary + lineEnd).toByteArray(Charsets.UTF_8))
                out.write(("Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"$lineEnd").toByteArray(Charsets.UTF_8))
                out.write(("Content-Type: application/octet-stream$lineEnd$lineEnd").toByteArray(Charsets.UTF_8))
                val buffer = ByteArray(32768)
                var bytesRead: Int
                while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                    out.write(buffer, 0, bytesRead)
                }
                out.write(lineEnd.toByteArray(Charsets.UTF_8))
                out.write((twoHyphens + boundary + twoHyphens + lineEnd).toByteArray(Charsets.UTF_8))
                sink.flush()
            }
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(body)
            .header("X-File-Name", URLEncoder.encode(fileName, "UTF-8"))
        exchange?.let { reqBuilder.header("X-WenBox-Key", it.publicKey) }
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val bodyText = resp.body?.string().orEmpty()
            Pair(code, if (exchange != null && code in 200..299) exchange.open(JSONObject(bodyText)).toString() else bodyText)
        }
    }
}
