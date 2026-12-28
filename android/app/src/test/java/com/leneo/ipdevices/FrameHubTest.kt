package com.leneo.ipdevices

import com.leneo.ipdevices.net.FrameHub
import com.leneo.ipdevices.net.HttpBridgeServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** A camera that sleeps without viewers leaves its last frame in the hub. Nobody may be served that frame. */
class FrameHubTest {
    private val hub = FrameHub()
    private val port = ServerSocket(0).use { it.localPort }
    private val server = HttpBridgeServer(port, hub, indexHtml = { "" }, infoJson = { "{}" }, resolveStream = { CAMERA })

    @Before
    fun start() {
        hub.publish(CAMERA, "old".toByteArray())
        server.start()
    }

    @After
    fun stop() = server.stop()

    @Test
    fun waitingSkipsTheOldFrame() {
        val before = hub.lastSeq(CAMERA)
        publishLater("new")
        assertEquals("new", String(hub.awaitNext(CAMERA, before, 2_000)!!.jpeg))
    }

    @Test
    fun aSilentCameraGivesNoFrameAndNotTheOldOne() {
        assertNull(hub.awaitNext(CAMERA, hub.lastSeq(CAMERA), 50))
    }

    @Test
    fun aSnapshotWakesTheCameraAndWaitsForItsNextFrame() {
        hub.addDemandListener { _, active -> if (active) publishLater("new") }
        val response = get("/cam/front/snapshot") { it.readBytes() }
        assertTrue(response, response.endsWith("\r\n\r\nnew"))
    }

    @Test
    fun aStreamDoesNotBeginWithTheOldFrame() {
        hub.addDemandListener { _, active -> if (active) publishLater("new") }
        val response = get("/cam/front/mjpeg") { input ->
            val seen = StringBuilder()
            while (!seen.endsWith("new")) seen.append(input.read().also { check(it >= 0) }.toChar())
            seen.toString().toByteArray()
        }
        assertTrue(response, "old" !in response)
    }

    private fun publishLater(text: String) {
        thread {
            Thread.sleep(100)
            hub.publish(CAMERA, text.toByteArray())
        }
    }

    private fun get(path: String, read: (java.io.InputStream) -> ByteArray): String {
        repeat(50) {
            val socket = runCatching { Socket("127.0.0.1", port) }.getOrNull() ?: return@repeat Thread.sleep(20)
            return socket.use {
                it.soTimeout = 3_000
                it.getOutputStream().write("GET $path HTTP/1.0\r\n\r\n".toByteArray())
                String(read(it.getInputStream()))
            }
        }
        error("the server did not start")
    }

    private companion object {
        const val CAMERA = "cam/front"
    }
}
