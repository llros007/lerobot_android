package com.leneo.ipdevices

import com.leneo.ipdevices.audio.WavCodec
import com.leneo.ipdevices.net.HttpRequestParser
import com.leneo.ipdevices.sensor.SensorMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeCoreTest {
    @Test
    fun sensorMathComputesLevelOrientationFromGravityOnly() {
        val orient = SensorMath.tiltFromAccelerometer(floatArrayOf(0f, 0f, 9.81f))
        assertNotNull(orient)
        assertEquals(0.0, orient!!.roll, 0.01)
        assertEquals(0.0, orient.pitch, 0.01)
        assertNull(orient.yaw)
        assertEquals("accelerometer", orient.source)
    }

    @Test
    fun sensorMathDetects90DegreePitch() {
        val orient = SensorMath.tiltFromAccelerometer(floatArrayOf(-9.81f, 0f, 0f))
        assertNotNull(orient)
        assertEquals(0.0, orient!!.roll, 0.05)
        assertEquals(Math.PI / 2.0, orient.pitch, 0.05)
    }

    @Test
    fun sensorMathHandlesIdentityQuaternion() {
        val orient = SensorMath.eulerFromRotationVector(floatArrayOf(0f, 0f, 0f, 1f))
        assertNotNull(orient)
        assertEquals(0.0, orient!!.roll, 0.01)
        assertEquals(0.0, orient.pitch, 0.01)
        assertEquals(0.0, orient.yaw!!, 0.01)
        assertEquals("rotation_vector", orient.source)
    }

    @Test
    fun wavCodecHeaderRoundTrip() {
        val hdr = WavCodec.streamingWavHeader(sampleRate = 16_000, channels = 1, bitsPerSample = 16)
        assertEquals(44, hdr.size)
        val parsed = WavCodec.parseHeader(hdr)
        assertNotNull(parsed)
        assertEquals(16_000, parsed!!.sampleRate)
        assertEquals(1, parsed.channels)
        assertEquals(16, parsed.bitsPerSample)
        assertEquals(44, parsed.dataOffset)
    }

    @Test
    fun wavCodecRejectsRawPcm() {
        val pcm = ByteArray(44) { it.toByte() }
        assertNull(WavCodec.parseHeader(pcm))
    }

    @Test
    fun httpParserExtractsMethodPathQueryAndHeaders() {
        val raw = "POST /display?mode=eyes&text=Hello%20Robot&gaze_x=-0.5 HTTP/1.1\r\n" +
            "Host: 192.168.43.10:8080\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: 14\r\n\r\n"
        val head = HttpRequestParser.parseHead(raw)
        assertEquals("POST", head.method)
        assertEquals("/display", head.path)
        assertEquals("eyes", head.query["mode"])
        assertEquals("Hello Robot", head.query["text"])
        assertEquals("-0.5", head.query["gaze_x"])
        assertEquals("application/json", head.headers["content-type"])
        assertEquals("14", head.headers["content-length"])
    }
}
