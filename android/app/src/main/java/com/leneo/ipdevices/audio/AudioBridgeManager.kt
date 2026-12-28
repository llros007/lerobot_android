package com.leneo.ipdevices.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin WAV header builder/parser (unit-testable on JVM).
 */
object WavCodec {
    data class WavFormat(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val dataOffset: Int,
        val dataLength: Long?,
    )

    /**
     * Build a 44-byte RIFF/WAVE header for live PCM streaming (unknown length = 0xFFFFFFFF).
     */
    fun streamingWavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int = 16): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(-1) // 0xFFFFFFFF unknown stream size
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // AudioFormat = 1 (PCM)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(-1) // 0xFFFFFFFF unknown stream size
        return buf.array()
    }

    /**
     * Parse a RIFF/WAVE header from the leading bytes of a stream. Returns null if not PCM WAV.
     */
    fun parseHeader(headerBytes: ByteArray, length: Int = headerBytes.size): WavFormat? {
        if (length < 44) return null
        if (String(headerBytes, 0, 4, Charsets.US_ASCII) != "RIFF") return null
        if (String(headerBytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        val bb = ByteBuffer.wrap(headerBytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        while (offset + 8 <= length) {
            val chunkId = String(headerBytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(offset + 4).toLong() and 0xFFFFFFFFL
            val chunkData = offset + 8
            if (chunkId == "fmt " && chunkData + 16 <= length) {
                val audioFmt = bb.getShort(chunkData).toInt() and 0xFFFF
                if (audioFmt != 1) return null // only linear PCM supported
                channels = bb.getShort(chunkData + 2).toInt() and 0xFFFF
                sampleRate = bb.getInt(chunkData + 4)
                bits = bb.getShort(chunkData + 14).toInt() and 0xFFFF
            } else if (chunkId == "data") {
                if (sampleRate <= 0 || channels <= 0 || bits <= 0) return null
                val dataLen = if (chunkSize == 0xFFFFFFFFL || chunkSize == 0L) null else chunkSize
                return WavFormat(
                    sampleRate = sampleRate,
                    channels = channels,
                    bitsPerSample = bits,
                    dataOffset = chunkData,
                    dataLength = dataLen,
                )
            }
            val padded = if (chunkSize % 2L == 1L) chunkSize + 1 else chunkSize
            val next = chunkData + padded
            if (next <= offset || next > length) break
            offset = next.toInt()
        }
        return null
    }
}

/**
 * Strictly on-demand audio bridge:
 * - GET  /audio/mic.pcm | /audio/mic.wav  (live AudioRecord capture)
 * - POST /audio/play                      (streaming WAV or raw PCM to AudioTrack)
 * - GET/POST /audio/volume                (media volume get/set)
 * - POST /audio/tts                       (optional Android TextToSpeech)
 */
class AudioBridgeManager(
    private val context: Context,
    private val onChanged: () -> Unit = {},
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val activeMicClients = AtomicInteger(0)
    private val micLock = Any()
    private val playLock = Any()
    private val ttsLock = Any()

    @Volatile
    var enabled: Boolean = true
        private set

    private var tts: TextToSpeech? = null
    private val ttsReady = AtomicBoolean(false)
    private var ttsFailed = false

    fun setEnabled(enable: Boolean) {
        enabled = enable
        onChanged()
    }

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun statusJson(): JSONObject {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return JSONObject()
            .put("enabled", enabled)
            .put("has_mic_permission", hasRecordPermission())
            .put("active_mic_clients", activeMicClients.get())
            .put("volume", Math.round((curVol.toDouble() / maxVol) * 100.0) / 100.0)
            .put("volume_step", curVol)
            .put("volume_max", maxVol)
            .put("tts_ready", ttsReady.get())
    }

    fun setVolume(level: Float): JSONObject {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = Math.round(level.coerceIn(0f, 1f) * maxVol).coerceIn(0, maxVol)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        onChanged()
        return statusJson()
    }

    @SuppressLint("MissingPermission")
    fun streamMic(
        out: OutputStream,
        sampleRate: Int,
        channels: Int,
        asWav: Boolean,
        sourceName: String?,
        isRunning: () -> Boolean,
    ): Result<Unit> {
        if (!enabled) return Result.failure(IllegalStateException("audio disabled"))
        if (!hasRecordPermission()) return Result.failure(SecurityException("RECORD_AUDIO permission not granted"))

        val rate = sampleRate.coerceIn(8_000, 48_000)
        val chCount = if (channels == 2) 2 else 1
        val channelMask = if (chCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val audioSource = when (sourceName?.lowercase()) {
            "voice_recognition", "asr" -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            "voice_communication", "voip" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            "camcorder" -> MediaRecorder.AudioSource.CAMCORDER
            "unprocessed" -> if (android.os.Build.VERSION.SDK_INT >= 24) {
                MediaRecorder.AudioSource.UNPROCESSED
            } else {
                MediaRecorder.AudioSource.MIC
            }
            else -> MediaRecorder.AudioSource.MIC
        }

        val minBuf = AudioRecord.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            return Result.failure(IllegalArgumentException("unsupported mic config: ${rate}Hz ${chCount}ch"))
        }
        val bufSize = maxOf(minBuf * 2, rate * chCount * 2 / 10) // >=100ms ring

        synchronized(micLock) {
            var recorder = createRecorder(audioSource, rate, channelMask, bufSize)
            if (recorder == null) {
                runCatching { Thread.sleep(100) }
                recorder = createRecorder(audioSource, rate, channelMask, bufSize)
            }
            if (recorder == null && audioSource != MediaRecorder.AudioSource.MIC) {
                recorder = createRecorder(MediaRecorder.AudioSource.MIC, rate, channelMask, bufSize)
            }
            if (recorder == null) {
                Log.w(TAG, "AudioRecord init failed: src=$audioSource rate=$rate ch=$chCount buf=$bufSize")
                return Result.failure(IllegalStateException("AudioRecord init failed"))
            }

            activeMicClients.incrementAndGet()
            onChanged()
            try {
                recorder.startRecording()
                val mime = if (asWav) "audio/wav" else "audio/L16; rate=$rate; channels=$chCount"
                val header = (
                    "HTTP/1.0 200 OK\r\n" +
                        "Content-Type: $mime\r\n" +
                        "Cache-Control: no-cache, no-store\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray()
                out.write(header)
                if (asWav) {
                    out.write(WavCodec.streamingWavHeader(rate, chCount, 16))
                }
                out.flush()

                // ~20ms chunks for low-latency ASR / voice pipelines
                val chunkBytes = (rate * chCount * 2 / 50).coerceIn(320, 8192)
                val buf = ByteArray(chunkBytes)
                while (isRunning() && enabled) {
                    val n = recorder.read(buf, 0, buf.size)
                    if (n > 0) {
                        out.write(buf, 0, n)
                        out.flush()
                    } else if (n < 0) {
                        break
                    }
                }
                return Result.success(Unit)
            } catch (_: Exception) {
                // Normal client disconnect
                return Result.success(Unit)
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                activeMicClients.decrementAndGet()
                onChanged()
            }
        }
    }

    fun playStream(
        rawInput: InputStream,
        contentLength: Long,
        defaultRate: Int,
        defaultChannels: Int,
    ): Result<JSONObject> {
        if (!enabled) return Result.failure(IllegalStateException("audio disabled"))
        val input = if (rawInput is BufferedInputStream) rawInput else BufferedInputStream(rawInput, 8192)
        val probeMax = if (contentLength in 1..256) contentLength.toInt() else 256
        val probe = ByteArray(probeMax)
        var probeLen = 0
        while (probeLen < probeMax) {
            val n = input.read(probe, probeLen, probeMax - probeLen)
            if (n <= 0) break
            probeLen += n
        }
        if (probeLen <= 0) return Result.failure(IllegalArgumentException("empty audio body"))

        val wav = WavCodec.parseHeader(probe, probeLen)
        val rate = (wav?.sampleRate ?: defaultRate).coerceIn(8_000, 48_000)
        val chCount = if ((wav?.channels ?: defaultChannels) == 2) 2 else 1
        val pcmStart = wav?.dataOffset ?: 0
        val channelMask = if (chCount == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            return Result.failure(IllegalArgumentException("unsupported playback config: ${rate}Hz ${chCount}ch"))
        }

        synchronized(playLock) {
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(channelMask)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (e: Exception) {
                return Result.failure(e)
            }

            var totalWritten = 0L
            try {
                track.play()
                val initialPcm = probeLen - pcmStart
                if (initialPcm > 0) {
                    val w = track.write(probe, pcmStart, initialPcm)
                    if (w > 0) totalWritten += w
                }
                var remaining = if (contentLength >= 0) (contentLength - probeLen).coerceAtLeast(0L) else Long.MAX_VALUE
                val buf = ByteArray(4096)
                while (remaining > 0 && enabled) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    val w = track.write(buf, 0, n)
                    if (w > 0) totalWritten += w
                    if (contentLength >= 0) remaining -= n
                }
                // Let the audio hardware finish draining the final buffer cleanly.
                val tailMs = ((totalWritten * 1000L) / (rate * chCount * 2L)).coerceIn(20L, 400L)
                runCatching { Thread.sleep(minOf(tailMs, 150L)) }
                track.stop()
                return Result.success(
                    JSONObject()
                        .put("ok", true)
                        .put("format", if (wav != null) "wav" else "pcm")
                        .put("sample_rate", rate)
                        .put("channels", chCount)
                        .put("bytes_played", totalWritten),
                )
            } catch (e: Exception) {
                Log.w(TAG, "playStream failed", e)
                return Result.failure(e)
            } finally {
                runCatching { track.release() }
            }
        }
    }

    fun speak(text: String, lang: String? = null, rate: Float = 1.0f, pitch: Float = 1.0f): Result<Unit> {
        if (!enabled) return Result.failure(IllegalStateException("audio disabled"))
        val clean = text.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("empty text"))
        val engine = ensureTts() ?: return Result.failure(IllegalStateException("TTS engine unavailable on device"))
        return try {
            if (!lang.isNullOrBlank()) {
                engine.language = Locale.forLanguageTag(lang)
            }
            engine.setSpeechRate(rate.coerceIn(0.25f, 3.0f))
            engine.setPitch(pitch.coerceIn(0.25f, 2.0f))
            val rc = engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "bridge_${System.currentTimeMillis()}")
            if (rc == TextToSpeech.SUCCESS) Result.success(Unit)
            else Result.failure(IllegalStateException("TTS speak returned $rc"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun ensureTts(): TextToSpeech? = synchronized(ttsLock) {
        if (ttsReady.get()) return tts
        if (ttsFailed) return null
        val latch = CountDownLatch(1)
        var statusOk = false
        val engine = try {
            TextToSpeech(context.applicationContext) { status ->
                statusOk = (status == TextToSpeech.SUCCESS)
                ttsReady.set(statusOk)
                if (!statusOk) ttsFailed = true
                latch.countDown()
            }
        } catch (e: Exception) {
            Log.w(TAG, "TTS init error", e)
            ttsFailed = true
            return null
        }
        latch.await(3, TimeUnit.SECONDS)
        if (!statusOk) {
            runCatching { engine.shutdown() }
            ttsFailed = true
            return null
        }
        tts = engine
        return engine
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(
        audioSource: Int,
        rate: Int,
        channelMask: Int,
        bufSize: Int,
    ): AudioRecord? {
        val rec = try {
            AudioRecord(audioSource, rate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord ctor failed (src=$audioSource rate=$rate)", e)
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return null
        }
        return rec
    }

    fun stop() {
        synchronized(ttsLock) {
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            ttsReady.set(false)
        }
    }

    companion object {
        private const val TAG = "AudioBridge"
    }
}
