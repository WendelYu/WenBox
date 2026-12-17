package com.landrop.server

import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

class LanServerEncodingTest {

    @Test
    fun readUtf8StreamPreservesChineseBytes() {
        val json = """{"name":"Win电脑-123","roomName":"小米手机的房间"}"""
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val decoded = LanServer.readUtf8Stream(ByteArrayInputStream(bytes), bytes.size)
        assertEquals(json, decoded)
    }

    @Test
    fun nanoHttpdPostWithoutCharsetPreservesChinese() {
        val captured = AtomicReference<String?>()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                captured.set(LanServer.readUtf8PostBody(session))
                return newFixedLengthResponse(Response.Status.OK, "application/json; charset=UTF-8", """{"success":true}""")
            }
        }
        server.start()
        try {
            val payload = """{"name":"Win电脑-582","roomName":"测试设备的主房间"}"""
            val payloadBytes = payload.toByteArray(StandardCharsets.UTF_8)
            val conn = (URL("http://127.0.0.1:${server.listeningPort}/api/room/heartbeat").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                // Intentionally omit "; charset=utf-8" to reproduce NanoHTTPD 2.3.1's US-ASCII default bug.
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(payloadBytes.size)
            }
            conn.outputStream.use { it.write(payloadBytes) }
            assertEquals(200, conn.responseCode)
            conn.inputStream.use { it.readBytes() }

            val received = captured.get()
            assertNotNull(received)
            assertFalse("Decoded POST body must not contain replacement characters", received!!.contains('\uFFFD'))
            assertEquals(payload, received)
        } finally {
            server.stop()
        }
    }
}
