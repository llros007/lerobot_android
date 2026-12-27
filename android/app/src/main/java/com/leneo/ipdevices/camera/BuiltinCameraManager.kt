package com.leneo.ipdevices.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.leneo.ipdevices.R
import com.leneo.ipdevices.model.CameraInfo
import com.leneo.ipdevices.net.FrameHub
import com.leneo.ipdevices.util.JpegEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BuiltinCameraManager(
    private val context: Context,
    private val hub: FrameHub,
    private val onChanged: () -> Unit = {},
) {
    data class DeviceMeta(
        val cameraId: String,
        val facing: String,
        val label: String,
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val sessions = ConcurrentHashMap<String, OpenedCamera>()
    private val errors = ConcurrentHashMap<String, String>()
    private val torchFlags = ConcurrentHashMap<String, Boolean>()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile var targetWidth = 1280
        private set
    @Volatile var targetHeight = 720
        private set
    @Volatile var targetFps = 30
        private set
    @Volatile var jpegQuality = 70
        private set
    @Volatile var streamFormat = "jpeg"
        private set
    @Volatile var aeLock = false
        private set
    @Volatile var exposureComp = 0
        private set

    fun configure(
        width: Int? = null,
        height: Int? = null,
        fps: Int? = null,
        quality: Int? = null,
        format: String? = null,
        aeLock: Boolean? = null,
        exposureComp: Int? = null,
        reopenIfNeeded: Boolean = true,
    ) {
        var needsReopen = false
        width?.coerceIn(160, 4096)?.let {
            if (it != targetWidth) { targetWidth = it; needsReopen = true }
        }
        height?.coerceIn(120, 3072)?.let {
            if (it != targetHeight) { targetHeight = it; needsReopen = true }
        }
        fps?.coerceIn(1, 60)?.let {
            if (it != targetFps) { targetFps = it; needsReopen = true }
        }
        quality?.coerceIn(20, 100)?.let { jpegQuality = it }
        format?.lowercase()?.takeIf { it == "jpeg" || it == "yuv" }?.let {
            if (it != streamFormat) { streamFormat = it; needsReopen = true }
        }
        aeLock?.let { this.aeLock = it }
        exposureComp?.let { this.exposureComp = it }

        val activeIds = sessions.keys.toList()
        if (reopenIfNeeded && needsReopen && activeIds.isNotEmpty()) {
            start()
            val h = handler
            val reopenIds = activeIds.filter { id ->
                val facing = sessions[id]?.facing ?: ""
                wanted(id, facing)
            }
            if (h != null) {
                h.post {
                    activeIds.forEach { id -> close(id) }
                    if (reopenIds.isNotEmpty()) {
                        h.postDelayed({
                            reopenIds.forEach { id ->
                                if (!sessions.containsKey(id)) open(id)
                            }
                        }, 150L)
                    }
                }
            } else {
                activeIds.forEach { id -> close(id) }
                reopenIds.forEach { id -> open(id) }
            }
        } else {
            activeIds.forEach { id -> updateRepeatingRequest(id) }
        }
    }

    fun setTorch(cameraId: String, on: Boolean) {
        torchFlags[cameraId] = on
        updateRepeatingRequest(cameraId)
    }

    fun start() {
        if (thread != null) return
        thread = HandlerThread("builtin-camera").also { it.start() }
        handler = Handler(thread!!.looper)
    }

    fun stop() {
        sessions.keys.toList().forEach { close(it) }
        thread?.quitSafely()
        thread = null
        handler = null
    }

    fun listDevices(): List<DeviceMeta> {
        return try {
            cameraManager.cameraIdList.map { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = facingName(chars.get(CameraCharacteristics.LENS_FACING))
                DeviceMeta(id, facing, facingLabel(facing, id))
            }
        } catch (e: Exception) {
            Log.e(TAG, "listDevices", e)
            emptyList()
        }
    }

    fun infos(): List<CameraInfo> {
        return listDevices().map { meta ->
            CameraInfo(
                id = meta.cameraId,
                kind = "builtin",
                label = meta.label,
                facing = meta.facing,
                opened = sessions.containsKey(meta.cameraId),
                error = errors[meta.cameraId],
                path = aliasPath(meta),
            )
        }
    }

    fun backCameraId(): String? = listDevices().firstOrNull { it.facing == "back" }?.cameraId
    fun frontCameraId(): String? = listDevices().firstOrNull { it.facing == "front" }?.cameraId
    fun resolveAlias(alias: String): String? = when (alias) {
        "back" -> backCameraId()
        "front" -> frontCameraId()
        else -> if (listDevices().any { it.cameraId == alias }) alias else null
    }

    @SuppressLint("MissingPermission")
    fun open(cameraId: String, targetWidth: Int = this.targetWidth, targetHeight: Int = this.targetHeight) {
        start()
        if (sessions.containsKey(cameraId)) return
        val h = handler ?: return
        errors.remove(cameraId)
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    try {
                        startSession(camera, targetWidth, targetHeight)
                    } catch (e: Exception) {
                        errors[cameraId] = e.message ?: "open session failed"
                        camera.close()
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    close(cameraId)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    errors[cameraId] = "camera error $error"
                    close(cameraId)
                }
            }, h)
        } catch (e: Exception) {
            errors[cameraId] = e.message ?: "openCamera failed"
            onChanged()
            Log.e(TAG, "open $cameraId", e)
        }
    }

    fun close(cameraId: String) {
        val facing = listDevices().firstOrNull { it.cameraId == cameraId }?.facing
        val opened = sessions.remove(cameraId)
        if (opened != null) {
            val h = handler
            if (h == null || Looper.myLooper() == h.looper) {
                opened.release()
            } else {
                val latch = CountDownLatch(1)
                val posted = h.post {
                    try {
                        opened.release()
                    } finally {
                        latch.countDown()
                    }
                }
                if (posted) {
                    runCatching { latch.await(1500L, TimeUnit.MILLISECONDS) }
                } else {
                    opened.release()
                }
            }
        }
        hub.remove("cam/$cameraId")
        if (facing == "front" || facing == "back") hub.remove("cam/$facing")
        onChanged()
    }

    fun isOpen(cameraId: String) = sessions.containsKey(cameraId)

    private fun buildCaptureRequest(
        camera: CameraDevice,
        chars: CameraCharacteristics,
        surface: Surface,
    ): CaptureRequest {
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_LOCK, aeLock)
            val compRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            if (compRange != null && exposureComp != 0) {
                set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    exposureComp.coerceIn(compRange.lower, compRange.upper),
                )
            }
            if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                val flash = if (torchFlags[camera.id] == true) {
                    CaptureRequest.FLASH_MODE_TORCH
                } else {
                    CaptureRequest.FLASH_MODE_OFF
                }
                set(CaptureRequest.FLASH_MODE, flash)
            }
            chooseFps(chars, targetFps)?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            set(CaptureRequest.JPEG_QUALITY, jpegQuality.toByte())
        }.build()
    }

    private fun updateRepeatingRequest(cameraId: String) {
        val opened = sessions[cameraId] ?: return
        val h = handler ?: return
        h.post {
            runCatching {
                val chars = cameraManager.getCameraCharacteristics(cameraId)
                val req = buildCaptureRequest(opened.device, chars, opened.reader.surface)
                opened.updateRequest(req, h)
            }.onFailure { e ->
                Log.w(TAG, "updateRepeatingRequest $cameraId", e)
            }
        }
    }

    private fun startSession(camera: CameraDevice, targetWidth: Int, targetHeight: Int) {
        val chars = cameraManager.getCameraCharacteristics(camera.id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("no stream map")
        val useYuv = streamFormat == "yuv"
        val imageFormat = if (useYuv) ImageFormat.YUV_420_888 else ImageFormat.JPEG
        val sizes = map.getOutputSizes(imageFormat) ?: emptyArray()
        if (sizes.isEmpty()) {
            errors[camera.id] = "no ${formatName(imageFormat)} output sizes"
            camera.close()
            onChanged()
            return
        }
        val size = chooseSize(sizes, targetWidth, targetHeight)
        val facing = facingName(chars.get(CameraCharacteristics.LENS_FACING))
        Log.i(TAG, "open ${camera.id} $facing ${size.width}x${size.height} ${formatName(imageFormat)}")
        val reader = ImageReader.newInstance(size.width, size.height, imageFormat, 3)
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (!wanted(camera.id, facing)) return@setOnImageAvailableListener
                val jpeg = try {
                    JpegEncoder.imageToJpeg(image, jpegQuality)
                } catch (_: IllegalStateException) {
                    null
                } ?: return@setOnImageAvailableListener
                hub.publish("cam/${camera.id}", jpeg)
                if (facing == "back" || facing == "front") hub.publish("cam/$facing", jpeg)
            } finally {
                runCatching { image.close() }
            }
        }, handler)

        val surface: Surface = reader.surface
        camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                val req = buildCaptureRequest(camera, chars, surface)
                val opened = OpenedCamera(camera, session, reader, req, facing)
                sessions[camera.id] = opened
                opened.startRepeating(handler)
                onChanged()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                errors[camera.id] = "configure failed"
                reader.close()
                camera.close()
                onChanged()
            }
        }, handler)
    }

    private fun wanted(cameraId: String, facing: String): Boolean {
        val ids = mutableListOf("cam/$cameraId")
        if (facing == "front" || facing == "back") ids += "cam/$facing"
        return hub.hasViewer(*ids.toTypedArray())
    }

    private fun aliasPath(meta: DeviceMeta): String {
        val primary = when (meta.facing) {
            "back" -> backCameraId()
            "front" -> frontCameraId()
            else -> null
        }
        return if (primary == meta.cameraId) "/cam/${meta.facing}/mjpeg" else "/cam/${meta.cameraId}/mjpeg"
    }

    private fun facingLabel(facing: String, cameraId: String): String = when (facing) {
        "back" -> context.getString(R.string.camera_back)
        "front" -> context.getString(R.string.camera_front)
        "external" -> context.getString(R.string.camera_external, cameraId)
        else -> context.getString(R.string.camera_builtin_generic, cameraId)
    }

    private fun facingName(facing: Int?): String = when (facing) {
        CameraCharacteristics.LENS_FACING_FRONT -> "front"
        CameraCharacteristics.LENS_FACING_BACK -> "back"
        2 -> "external"
        else -> "unknown"
    }

    private fun formatName(format: Int): String = when (format) {
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        else -> format.toString()
    }

    private fun chooseSize(sizes: Array<Size>, tw: Int, th: Int): Size {
        if (sizes.isEmpty()) return Size(640, 480)
        val exact = sizes.find { it.width == tw && it.height == th }
        if (exact != null) return exact
        return sizes.minBy { kotlin.math.abs(it.width * it.height - tw * th) }
    }

    private fun chooseFps(chars: CameraCharacteristics, preferredFps: Int = 30): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges.firstOrNull { it.lower == preferredFps && it.upper == preferredFps }
            ?: ranges.filter { it.upper >= preferredFps }.minByOrNull { (it.upper - preferredFps) + (it.upper - it.lower) }
            ?: ranges.filter { it.upper >= 24 }.minByOrNull { it.upper - it.lower }
            ?: ranges.maxByOrNull { it.upper }
    }

    private class OpenedCamera(
        val device: CameraDevice,
        val session: CameraCaptureSession,
        val reader: ImageReader,
        @Volatile var request: CaptureRequest,
        val facing: String,
    ) {
        @Volatile
        private var repeating = false

        fun startRepeating(handler: Handler?) {
            if (repeating) return
            try {
                session.setRepeatingRequest(request, null, handler)
                repeating = true
            } catch (e: Exception) {
                Log.w(TAG, "startRepeating ${device.id}", e)
            }
        }

        fun updateRequest(newRequest: CaptureRequest, handler: Handler?) {
            request = newRequest
            if (repeating) {
                session.setRepeatingRequest(newRequest, null, handler)
            }
        }

        fun stopRepeating() {
            if (!repeating) return
            try {
                session.stopRepeating()
            } catch (_: Exception) {
            }
            repeating = false
        }

        fun release() {
            try { session.stopRepeating() } catch (_: Exception) {}
            try { session.close() } catch (_: Exception) {}
            try { reader.close() } catch (_: Exception) {}
            try { device.close() } catch (_: Exception) {}
            repeating = false
        }
    }

    companion object {
        private const val TAG = "BuiltinCam"

        fun availableFacings(context: Context): Set<String> {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return try {
                manager.cameraIdList.mapNotNull { id ->
                    when (manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_FRONT -> "front"
                        CameraCharacteristics.LENS_FACING_BACK -> "back"
                        else -> null
                    }
                }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }
    }
}
