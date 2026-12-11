package com.sebialex.agent

import com.sebialex.agent.data.llm.PollinationsVideo
import com.sebialex.agent.domain.agent.KeyPool
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Video generation through Pollinations: no key at all fails with a readable message (video has
 * no free anonymous tier, unlike images), a saved key runs `GET /video/<prompt>` with Bearer auth
 * and the video bytes come back.
 */
class PollinationsVideoTest {

    private class NoKeys : KeyPool {
        override fun activeKey(provider: String) = null
        override fun keyCount(provider: String) = 0
        override fun rotateKey(provider: String, failed: String, reason: String) = null
    }

    private class OneKey(private val key: String) : KeyPool {
        override fun activeKey(provider: String) = key
        override fun keyCount(provider: String) = 1
        override fun rotateKey(provider: String, failed: String, reason: String) = null
    }

    /** A one-connection-at-a-time HTTP server answering each GET the same way. */
    private class FakeGen(private val code: Int, private val body: ByteArray = byteArrayOf(5, 4, 3, 2)) {
        val socket = ServerSocket(0)
        val requestLine = AtomicReference("")
        val headers = AtomicReference("")

        fun root(): String = "http://localhost:${socket.localPort}"

        fun start() {
            thread(isDaemon = true) {
                while (true) {
                    val conn = runCatching { socket.accept() }.getOrNull() ?: return@thread
                    try {
                        conn.use {
                            val input = BufferedInputStream(it.getInputStream())
                            requestLine.set(readLine(input))
                            val head = StringBuilder()
                            while (true) {
                                val line = readLine(input)
                                if (line.isNullOrEmpty()) break
                                head.append(line).append('\n')
                            }
                            headers.set(head.toString())
                            it.getOutputStream().write(
                                ("HTTP/1.1 $code OK\r\n" +
                                    "Content-Type: video/mp4\r\n" +
                                    "Content-Length: ${body.size}\r\n" +
                                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
                            )
                            it.getOutputStream().write(body)
                        }
                    } catch (_: Exception) {
                        return@thread
                    }
                }
            }
        }

        fun stop() = socket.close()

        private fun readLine(input: BufferedInputStream): String {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            return sb.toString()
        }
    }

    @Test fun withoutAKeyItExplainsThatVideoHasNoFreeTier() {
        val v = PollinationsVideo(NoKeys(), PollinationsVideo.DEFAULT_MODEL)
        val e = runBlocking { runCatching { v.generate("a kite over the sea", null, null, null) } }.exceptionOrNull()
        assertTrue(e!!.message, e.message!!.contains("no free anonymous tier"))
        assertTrue(e.message, e.message!!.contains("Settings > Models > Pollinations"))
    }

    @Test fun aKeyRunsTheVideoEndpointWithTheModelAndBearer() = runBlocking {
        val fake = FakeGen(200)
        fake.start()
        try {
            val v = PollinationsVideo(OneKey("sk_vid"), PollinationsVideo.DEFAULT_MODEL, genRoot = fake.root())
            val out = v.generate("a kite over the sea", null, null, null)
            assertArrayEquals(byteArrayOf(5, 4, 3, 2), out.bytes)
            assertEquals("video/mp4", out.mime)
            val line = fake.requestLine.get()
            assertTrue(line, line.startsWith("GET /video/a%20kite%20over%20the%20sea?"))
            assertTrue(line, "model=bytedance%2Fseedance-2.5-flash" in line)
            assertTrue(fake.headers.get(), "Authorization: Bearer sk_vid" in fake.headers.get())
        } finally {
            fake.stop()
        }
    }

    @Test fun aSpentKeyProducesAReadableFailure() = runBlocking {
        val fake = FakeGen(402, body = """{"error":{"message":"out of pollen"}}""".toByteArray())
        fake.start()
        try {
            val v = PollinationsVideo(OneKey("bad"), PollinationsVideo.DEFAULT_MODEL, genRoot = fake.root())
            val e = runBlocking { runCatching { v.generate("x", null, null, null) } }.exceptionOrNull()
            assertTrue(e!!.message, e.message!!.contains("spent or"))
            assertTrue(e.message, e.message!!.contains("out of pollen"))
        } finally {
            fake.stop()
        }
    }
}
