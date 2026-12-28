package com.leneo.ipdevices.hardware

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.lifecycle.MutableLiveData
import com.leneo.ipdevices.camera.BuiltinCameraManager
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware control bridge: camera flashlight/torch (coordinated with active
 * Camera2 streaming sessions), haptic vibrator, and display / RobotEyes HUD state.
 */
class HardwareControlManager(
    private val context: Context,
    private val builtinCamera: BuiltinCameraManager,
    private val onChanged: () -> Unit = {},
) {
    data class DisplayState(
        /** "auto" (upstream PC-write triggers eyes), "dashboard", "eyes", or "black" */
        val mode: String = "auto",
        val gazeX: Float? = null,
        val gazeY: Float? = null,
        val statusText: String? = null,
        val brightness: Float? = null,
        val keepScreenOn: Boolean? = null,
        val blinkSeq: Long = 0L,
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val blinkCounter = AtomicLong(0L)
    private val displayLock = Any()

    @Volatile
    private var latestDisplayState = DisplayState()

    val displayState = MutableLiveData(DisplayState())

    @Volatile
    var enabled: Boolean = true
        private set

    @Volatile
    var torchOn: Boolean = false
        private set

    fun setEnabled(enable: Boolean) {
        enabled = enable
        if (!enable && torchOn) {
            runCatching { setTorch(false) }
        }
        onChanged()
    }

    fun hasFlash(): Boolean = flashCameraId() != null

    fun setTorch(on: Boolean): Result<Boolean> {
        if (!enabled) return Result.failure(IllegalStateException("hardware controls disabled"))
        val camId = flashCameraId() ?: return Result.failure(IllegalStateException("no flash unit"))
        return try {
            // If Camera2 currently owns this camera, switch FLASH_MODE_TORCH on the active session.
            if (builtinCamera.isOpen(camId)) {
                builtinCamera.setTorch(camId, on)
            } else {
                cameraManager.setTorchMode(camId, on)
            }
            torchOn = on
            onChanged()
            Result.success(on)
        } catch (e: Exception) {
            Log.w(TAG, "setTorch($on) failed", e)
            Result.failure(e)
        }
    }

    fun toggleTorch(): Result<Boolean> = setTorch(!torchOn)

    fun vibrate(durationMs: Long, amplitude: Int = -1): Result<Unit> {
        if (!enabled) return Result.failure(IllegalStateException("hardware controls disabled"))
        val ms = durationMs.coerceIn(10L, 10_000L)
        return try {
            val vibrator = vibrator() ?: return Result.failure(IllegalStateException("no vibrator"))
            if (!vibrator.hasVibrator()) return Result.failure(IllegalStateException("device has no vibrator"))
            if (Build.VERSION.SDK_INT >= 26) {
                val amp = if (amplitude in 1..255) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
                vibrator.vibrate(VibrationEffect.createOneShot(ms, amp))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(ms)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "vibrate failed", e)
            Result.failure(e)
        }
    }

    fun updateDisplay(
        mode: String? = null,
        gazeX: Float? = null,
        gazeY: Float? = null,
        clearGaze: Boolean = false,
        statusText: String? = null,
        clearStatusText: Boolean = false,
        brightness: Float? = null,
        keepScreenOn: Boolean? = null,
        blink: Boolean = false,
    ): DisplayState {
        val next = synchronized(displayLock) {
            val cur = latestDisplayState
            val nextMode = mode?.lowercase()?.takeIf { it in VALID_MODES } ?: cur.mode
            cur.copy(
                mode = nextMode,
                gazeX = when {
                    clearGaze -> null
                    gazeX != null -> gazeX.coerceIn(-1f, 1f)
                    else -> cur.gazeX
                },
                gazeY = when {
                    clearGaze -> null
                    gazeY != null -> gazeY.coerceIn(-1f, 1f)
                    else -> cur.gazeY
                },
                statusText = when {
                    clearStatusText -> null
                    statusText != null -> statusText.take(120)
                    else -> cur.statusText
                },
                brightness = brightness?.coerceIn(0f, 1f) ?: cur.brightness,
                keepScreenOn = keepScreenOn ?: cur.keepScreenOn,
                blinkSeq = if (blink) blinkCounter.incrementAndGet() else cur.blinkSeq,
            ).also { latestDisplayState = it }
        }
        displayState.postValue(next)
        onChanged()
        return next
    }

    fun statusJson(): JSONObject {
        val disp = latestDisplayState
        return JSONObject()
            .put("enabled", enabled)
            .put("has_flash", hasFlash())
            .put("torch_on", torchOn)
            .put("has_vibrator", vibrator()?.hasVibrator() == true)
            .put(
                "display",
                JSONObject()
                    .put("mode", disp.mode)
                    .put("gaze_x", disp.gazeX?.toDouble() ?: JSONObject.NULL)
                    .put("gaze_y", disp.gazeY?.toDouble() ?: JSONObject.NULL)
                    .put("status_text", disp.statusText ?: JSONObject.NULL)
                    .put("brightness", disp.brightness?.toDouble() ?: JSONObject.NULL)
                    .put("keep_screen_on", disp.keepScreenOn ?: JSONObject.NULL),
            )
    }

    fun stop() {
        if (torchOn) {
            runCatching {
                val camId = flashCameraId()
                if (camId != null && !builtinCamera.isOpen(camId)) {
                    cameraManager.setTorchMode(camId, false)
                }
            }
            torchOn = false
        }
    }

    private fun flashCameraId(): String? = runCatching {
        cameraManager.cameraIdList.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }.getOrNull()

    private fun vibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    companion object {
        private const val TAG = "HardwareCtrl"
        private val VALID_MODES = setOf("auto", "dashboard", "eyes", "black")
    }
}
