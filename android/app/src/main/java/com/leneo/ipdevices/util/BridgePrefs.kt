package com.leneo.ipdevices.util

import android.content.Context
import org.json.JSONObject

/**
 * Persisted feature toggles and runtime tuning for the bridge service.
 *
 * Defaults preserve full backward compatibility with upstream lerobot_android
 * (cameras, UVC, and USB serial enabled; boot start and GNSS opt-in).
 */
object BridgePrefs {
    private const val FILE = "bridge_features"
    private const val BOOT_FILE = "ip_devices"

    const val KEY_UVC = "enable_uvc"
    const val KEY_SERIAL = "enable_serial"
    const val KEY_SENSORS = "enable_sensors"
    const val KEY_AUDIO = "enable_audio"
    const val KEY_CONTROLS = "enable_controls"
    const val KEY_LOCATION = "enable_location"
    const val KEY_START_ON_BOOT = "start_on_boot"

    const val KEY_CAM_WIDTH = "cam_width"
    const val KEY_CAM_HEIGHT = "cam_height"
    const val KEY_CAM_FPS = "cam_fps"
    const val KEY_CAM_QUALITY = "cam_quality"
    const val KEY_CAM_FORMAT = "cam_format"
    const val KEY_SENSOR_RATE_HZ = "sensor_rate_hz"

    const val DEFAULT_CAM_WIDTH = 1280
    const val DEFAULT_CAM_HEIGHT = 720
    const val DEFAULT_CAM_FPS = 30
    const val DEFAULT_CAM_QUALITY = 70
    const val DEFAULT_CAM_FORMAT = "jpeg"
    const val DEFAULT_SENSOR_RATE_HZ = 50

    fun uvcEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_UVC, true)

    fun setUvcEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_UVC, enabled).apply()

    fun serialEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SERIAL, true)

    fun setSerialEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_SERIAL, enabled).apply()

    fun sensorsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SENSORS, true)

    fun setSensorsEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_SENSORS, enabled).apply()

    fun audioEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUDIO, true)

    fun setAudioEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_AUDIO, enabled).apply()

    fun controlsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CONTROLS, true)

    fun setControlsEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_CONTROLS, enabled).apply()

    fun locationEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LOCATION, false)

    fun setLocationEnabled(context: Context, enabled: Boolean) =
        prefs(context).edit().putBoolean(KEY_LOCATION, enabled).apply()

    fun startOnBoot(context: Context): Boolean =
        bootPrefs(context).getBoolean(KEY_START_ON_BOOT, false)

    fun setStartOnBoot(context: Context, enabled: Boolean) =
        bootPrefs(context).edit().putBoolean(KEY_START_ON_BOOT, enabled).apply()

    fun cameraWidth(context: Context): Int =
        prefs(context).getInt(KEY_CAM_WIDTH, DEFAULT_CAM_WIDTH).coerceIn(160, 4096)

    fun cameraHeight(context: Context): Int =
        prefs(context).getInt(KEY_CAM_HEIGHT, DEFAULT_CAM_HEIGHT).coerceIn(120, 3072)

    fun cameraFps(context: Context): Int =
        prefs(context).getInt(KEY_CAM_FPS, DEFAULT_CAM_FPS).coerceIn(1, 60)

    fun jpegQuality(context: Context): Int =
        prefs(context).getInt(KEY_CAM_QUALITY, DEFAULT_CAM_QUALITY).coerceIn(20, 100)

    fun cameraFormat(context: Context): String =
        prefs(context).getString(KEY_CAM_FORMAT, DEFAULT_CAM_FORMAT)
            ?.lowercase()
            ?.takeIf { it == "jpeg" || it == "yuv" }
            ?: DEFAULT_CAM_FORMAT

    fun setCameraConfig(
        context: Context,
        width: Int? = null,
        height: Int? = null,
        fps: Int? = null,
        quality: Int? = null,
        format: String? = null,
    ) {
        val editor = prefs(context).edit()
        width?.let { editor.putInt(KEY_CAM_WIDTH, it.coerceIn(160, 4096)) }
        height?.let { editor.putInt(KEY_CAM_HEIGHT, it.coerceIn(120, 3072)) }
        fps?.let { editor.putInt(KEY_CAM_FPS, it.coerceIn(1, 60)) }
        quality?.let { editor.putInt(KEY_CAM_QUALITY, it.coerceIn(20, 100)) }
        format?.lowercase()?.takeIf { it == "jpeg" || it == "yuv" }?.let {
            editor.putString(KEY_CAM_FORMAT, it)
        }
        editor.apply()
    }

    fun sensorRateHz(context: Context): Int =
        prefs(context).getInt(KEY_SENSOR_RATE_HZ, DEFAULT_SENSOR_RATE_HZ).coerceIn(1, 200)

    fun setSensorRateHz(context: Context, hz: Int) =
        prefs(context).edit().putInt(KEY_SENSOR_RATE_HZ, hz.coerceIn(1, 200)).apply()

    fun toJson(context: Context): JSONObject = JSONObject()
        .put("back_camera", CameraPrefs.backEnabled(context))
        .put("front_camera", CameraPrefs.frontEnabled(context))
        .put("uvc", uvcEnabled(context))
        .put("serial", serialEnabled(context))
        .put("sensors", sensorsEnabled(context))
        .put("audio", audioEnabled(context))
        .put("controls", controlsEnabled(context))
        .put("location", locationEnabled(context))
        .put("start_on_boot", startOnBoot(context))
        .put("camera_width", cameraWidth(context))
        .put("camera_height", cameraHeight(context))
        .put("camera_fps", cameraFps(context))
        .put("jpeg_quality", jpegQuality(context))
        .put("camera_format", cameraFormat(context))
        .put("sensor_rate_hz", sensorRateHz(context))

    fun parseBool(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> null
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun bootPrefs(context: Context) =
        context.getSharedPreferences(BOOT_FILE, Context.MODE_PRIVATE)
}
