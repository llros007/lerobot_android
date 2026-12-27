package com.leneo.ipdevices.sensor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Pure math helpers for sensor orientation and key naming, kept independent
 * of Android framework classes so they can be verified directly in JVM unit tests.
 */
object SensorMath {
    data class OrientationRad(
        val roll: Double,
        val pitch: Double,
        val yaw: Double?,
        val source: String,
    )

    /**
     * Gravity-only roll and pitch from accelerometer [ax, ay, az] (m/s^2).
     * Works on phones without gyroscope or magnetometer.
     */
    fun tiltFromAccelerometer(accel: FloatArray): OrientationRad? {
        if (accel.size < 3) return null
        val ax = accel[0].toDouble()
        val ay = accel[1].toDouble()
        val az = accel[2].toDouble()
        val norm = sqrt(ax * ax + ay * ay + az * az)
        if (norm < 1e-3) return null
        val roll = atan2(ay, az)
        val pitch = atan2(-ax, sqrt(ay * ay + az * az))
        return OrientationRad(roll = roll, pitch = pitch, yaw = null, source = "accelerometer")
    }

    /**
     * Convert unit quaternion [qx, qy, qz, qw] (Android rotation vector) to
     * intrinsic ZYX Euler angles [roll, pitch, yaw] in radians.
     */
    fun eulerFromRotationVector(rv: FloatArray): OrientationRad? {
        if (rv.size < 3) return null
        val qx = rv[0].toDouble()
        val qy = rv[1].toDouble()
        val qz = rv[2].toDouble()
        val qw = if (rv.size >= 4) {
            rv[3].toDouble()
        } else {
            val t = 1.0 - (qx * qx + qy * qy + qz * qz)
            if (t > 0.0) sqrt(t) else 0.0
        }
        val sinrCosp = 2.0 * (qw * qx + qy * qz)
        val cosrCosp = 1.0 - 2.0 * (qx * qx + qy * qy)
        val roll = atan2(sinrCosp, cosrCosp)

        val sinp = (2.0 * (qw * qy - qz * qx)).coerceIn(-1.0, 1.0)
        val pitch = kotlin.math.asin(sinp)

        val sinyCosp = 2.0 * (qw * qz + qx * qy)
        val cosyCosp = 1.0 - 2.0 * (qy * qy + qz * qz)
        val yaw = atan2(sinyCosp, cosyCosp)
        return OrientationRad(roll = roll, pitch = pitch, yaw = yaw, source = "rotation_vector")
    }

    fun slugify(raw: String): String =
        raw.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifEmpty { "sensor" }

    fun canonicalSensorKey(type: Int, name: String): String = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "accelerometer"
        Sensor.TYPE_MAGNETIC_FIELD -> "magnetic_field"
        @Suppress("DEPRECATION")
        Sensor.TYPE_ORIENTATION -> "orientation"
        Sensor.TYPE_GYROSCOPE -> "gyroscope"
        Sensor.TYPE_LIGHT -> "light"
        Sensor.TYPE_PRESSURE -> "pressure"
        Sensor.TYPE_PROXIMITY -> "proximity"
        Sensor.TYPE_GRAVITY -> "gravity"
        Sensor.TYPE_LINEAR_ACCELERATION -> "linear_acceleration"
        Sensor.TYPE_ROTATION_VECTOR -> "rotation_vector"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "relative_humidity"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "ambient_temperature"
        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "magnetic_field_uncalibrated"
        Sensor.TYPE_GAME_ROTATION_VECTOR -> "game_rotation_vector"
        Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "gyroscope_uncalibrated"
        Sensor.TYPE_SIGNIFICANT_MOTION -> "significant_motion"
        Sensor.TYPE_STEP_DETECTOR -> "step_detector"
        Sensor.TYPE_STEP_COUNTER -> "step_counter"
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> "geomagnetic_rotation_vector"
        Sensor.TYPE_HEART_RATE -> "heart_rate"
        Sensor.TYPE_POSE_6DOF -> "pose_6dof"
        Sensor.TYPE_STATIONARY_DETECT -> "stationary_detect"
        Sensor.TYPE_MOTION_DETECT -> "motion_detect"
        Sensor.TYPE_HEART_BEAT -> "heart_beat"
        Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> "low_latency_offbody_detect"
        Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> "accelerometer_uncalibrated"
        Sensor.TYPE_HINGE_ANGLE -> "hinge_angle"
        else -> "vendor_${type}_${slugify(name)}"
    }
}

/**
 * Discovers and streams all Android hardware/composite sensors, battery/thermal
 * telemetry, and opt-in GNSS location on demand with zero idle CPU usage.
 */
class SensorBridgeManager(
    private val context: Context,
    private val onChanged: () -> Unit = {},
) {
    data class SensorDescriptor(
        val key: String,
        val sensor: Sensor,
        val type: Int,
        val name: String,
        val vendor: String,
        val maxRange: Float,
        val resolution: Float,
        val powerMa: Float,
        val minDelayUs: Int,
        val maxDelayUs: Int,
        val reportingMode: Int,
        val wakeUp: Boolean,
    )

    data class SensorSample(
        val key: String,
        val values: FloatArray,
        val accuracy: Int,
        val sensorTimestampNs: Long,
        val receivedUptimeMs: Long,
        val receivedWallMs: Long,
    )

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private val descriptors: List<SensorDescriptor> = discoverSensors()
    private val sensorToKey = HashMap<Sensor, String>().apply {
        descriptors.forEach { put(it.sensor, it.key) }
    }
    private val latest = ConcurrentHashMap<String, SensorSample>()
    private val activeStreams = AtomicInteger(0)
    private val lastPollMs = AtomicLong(0L)
    private val listening = AtomicBoolean(false)
    private val locationListening = AtomicBoolean(false)

    @Volatile
    var enabled: Boolean = true
        private set

    @Volatile
    var locationEnabled: Boolean = false
        private set

    @Volatile
    var targetRateHz: Int = 50
        private set

    @Volatile
    private var latestLocation: Location? = null

    @Volatile
    private var latestLocationWallMs: Long = 0L

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleShutdown = Runnable { maybeIdleStop() }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val key = sensorToKey[event.sensor] ?: return
            val nowUp = SystemClock.elapsedRealtime()
            val nowWall = System.currentTimeMillis()
            latest[key] = SensorSample(
                key = key,
                values = event.values.clone(),
                accuracy = event.accuracy,
                sensorTimestampNs = event.timestamp,
                receivedUptimeMs = nowUp,
                receivedWallMs = nowWall,
            )
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            latestLocation = location
            latestLocationWallMs = System.currentTimeMillis()
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    fun start(enabled: Boolean, locationEnabled: Boolean, rateHz: Int) {
        this.enabled = enabled
        this.locationEnabled = locationEnabled
        this.targetRateHz = rateHz.coerceIn(1, 200)
        if (!enabled) {
            stopHardwareListeners()
            stopLocationUpdates()
        } else if (locationEnabled) {
            startLocationUpdates()
        }
        onChanged()
    }

    fun stop() {
        mainHandler.removeCallbacks(idleShutdown)
        stopHardwareListeners()
        stopLocationUpdates()
        latest.clear()
        onChanged()
    }

    fun setEnabled(enable: Boolean) {
        enabled = enable
        if (!enable) {
            stopHardwareListeners()
            stopLocationUpdates()
        } else if (locationEnabled) {
            startLocationUpdates()
        }
        onChanged()
    }

    fun setLocationEnabled(enable: Boolean) {
        locationEnabled = enable
        if (enabled && enable) {
            startLocationUpdates()
        } else {
            stopLocationUpdates()
        }
        onChanged()
    }

    fun setRateHz(hz: Int) {
        val clamped = hz.coerceIn(1, 200)
        if (clamped == targetRateHz) return
        targetRateHz = clamped
        if (listening.get()) {
            stopHardwareListeners()
            startHardwareListeners()
        }
        onChanged()
    }

    fun isListening(): Boolean = listening.get()
    fun sensorCount(): Int = descriptors.size
    fun activeStreamCount(): Int = activeStreams.get()
    fun availableKeys(): List<String> = descriptors.map { it.key }

    fun catalogJson(): String {
        val arr = JSONArray()
        descriptors.forEach { d ->
            arr.put(
                JSONObject()
                    .put("key", d.key)
                    .put("name", d.name)
                    .put("vendor", d.vendor)
                    .put("type", d.type)
                    .put("max_range", d.maxRange.toDouble())
                    .put("resolution", d.resolution.toDouble())
                    .put("power_ma", d.powerMa.toDouble())
                    .put("min_delay_us", d.minDelayUs)
                    .put("max_delay_us", d.maxDelayUs)
                    .put("reporting_mode", reportingModeName(d.reportingMode))
                    .put("wake_up", d.wakeUp),
            )
        }
        return JSONObject()
            .put("enabled", enabled)
            .put("listening", listening.get())
            .put("rate_hz", targetRateHz)
            .put("count", descriptors.size)
            .put("sensors", arr)
            .toString(2)
    }

    fun snapshotJson(filter: Set<String>? = null, waitIfColdMs: Long = 350L): String {
        if (enabled) {
            touchDemand(waitIfColdMs)
        }
        return buildSnapshotObject(filter).toString(2)
    }

    fun stream(
        out: OutputStream,
        hz: Int,
        format: String,
        filter: Set<String>?,
        isRunning: () -> Boolean,
    ) {
        val rate = hz.coerceIn(1, 200)
        val intervalMs = (1000L / rate).coerceAtLeast(5L)
        val sse = format.equals("sse", ignoreCase = true)
        activeStreams.incrementAndGet()
        try {
            if (rate > targetRateHz) {
                setRateHz(rate)
            }
            touchDemand(waitIfColdMs = 250L)
            val mime = if (sse) "text/event-stream; charset=utf-8" else "application/x-ndjson; charset=utf-8"
            val header = (
                "HTTP/1.0 200 OK\r\n" +
                    "Content-Type: $mime\r\n" +
                    "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray()
            out.write(header)
            out.flush()

            while (isRunning() && enabled) {
                val t0 = SystemClock.elapsedRealtime()
                val line = buildSnapshotObject(filter).toString()
                val payload = if (sse) "data: $line\n\n" else "$line\n"
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
                val elapsed = SystemClock.elapsedRealtime() - t0
                val sleepMs = intervalMs - elapsed
                if (sleepMs > 0) Thread.sleep(sleepMs)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            activeStreams.decrementAndGet()
            scheduleIdleCheck()
        }
    }

    fun batteryJson(): JSONObject {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val pct = if (level >= 0) (level * 100.0 / scale) else -1.0
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val tempC = if (tempTenths != null && tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else null
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val statusCode = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pluggedCode = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val healthCode = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
        val present = intent?.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) ?: true
        val tech = intent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)

        val currentNowUa = runCatching {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        }.getOrNull()?.takeIf { it != Int.MIN_VALUE }
        val currentAvgUa = runCatching {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
        }.getOrNull()?.takeIf { it != Int.MIN_VALUE }
        val chargeCounterUah = runCatching {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        }.getOrNull()?.takeIf { it != Int.MIN_VALUE && it > 0 }

        return JSONObject().apply {
            if (pct >= 0) put("level_pct", Math.round(pct * 10.0) / 10.0)
            if (voltageMv > 0) put("voltage_mv", voltageMv)
            if (tempC != null) put("temperature_c", tempC)
            if (currentNowUa != null) put("current_ua", currentNowUa)
            if (currentAvgUa != null) put("current_avg_ua", currentAvgUa)
            if (chargeCounterUah != null) put("charge_counter_uah", chargeCounterUah)
            put("status", batteryStatusName(statusCode))
            put("plugged", pluggedName(pluggedCode))
            put("health", healthName(healthCode))
            put("present", present)
            if (!tech.isNullOrEmpty()) put("technology", tech)
        }
    }

    fun thermalJson(): JSONObject {
        val obj = JSONObject()
        if (Build.VERSION.SDK_INT >= 29 && powerManager != null) {
            obj.put("status", thermalStatusName(powerManager.currentThermalStatus))
        }
        val zones = JSONObject()
        runCatching {
            val dir = File("/sys/class/thermal")
            if (dir.canRead()) {
                dir.listFiles { f -> f.name.startsWith("thermal_zone") }?.sortedBy { it.name }?.take(12)?.forEach { z ->
                    val typeFile = File(z, "type")
                    val tempFile = File(z, "temp")
                    if (!typeFile.canRead() || !tempFile.canRead()) return@forEach
                    val type = runCatching { typeFile.readText().trim() }.getOrNull() ?: return@forEach
                    val raw = runCatching { tempFile.readText().trim().toLong() }.getOrNull() ?: return@forEach
                    if (raw > 0 && raw < 200_000) {
                        val tempC = if (raw > 1000) raw / 1000.0 else raw.toDouble()
                        zones.put(type, Math.round(tempC * 10.0) / 10.0)
                    }
                }
            }
        }
        if (zones.length() > 0) obj.put("zones_c", zones)
        return obj
    }

    fun gnssJson(): JSONObject {
        val loc = latestLocation ?: lastKnownLocation()
        val obj = JSONObject()
        obj.put("enabled", locationEnabled)
        obj.put("has_permission", hasLocationPermission())
        if (loc != null) {
            obj.put("lat", loc.latitude)
            obj.put("lon", loc.longitude)
            if (loc.hasAltitude()) obj.put("altitude_m", loc.altitude)
            if (loc.hasAccuracy()) obj.put("accuracy_m", loc.accuracy.toDouble())
            if (loc.hasSpeed()) obj.put("speed_mps", loc.speed.toDouble())
            if (loc.hasBearing()) obj.put("bearing_deg", loc.bearing.toDouble())
            obj.put("provider", loc.provider ?: "unknown")
            obj.put("time_ms", loc.time)
            if (latestLocationWallMs > 0) {
                obj.put("age_ms", (System.currentTimeMillis() - latestLocationWallMs).coerceAtLeast(0L))
            }
        }
        return obj
    }

    private fun buildSnapshotObject(filter: Set<String>?): JSONObject {
        val nowWall = System.currentTimeMillis()
        val nowUp = SystemClock.elapsedRealtime()
        val root = JSONObject()
        root.put("timestamp_ms", nowWall)
        root.put("uptime_ms", nowUp)
        root.put("enabled", enabled)
        root.put("rate_hz", targetRateHz)

        val sensorsObj = JSONObject()
        if (enabled) {
            descriptors.forEach { d ->
                if (filter != null && d.key !in filter) return@forEach
                val sample = latest[d.key] ?: return@forEach
                val vals = JSONArray()
                sample.values.forEach { v -> vals.put(v.toDouble()) }
                sensorsObj.put(
                    d.key,
                    JSONObject()
                        .put("values", vals)
                        .put("accuracy", sample.accuracy)
                        .put("timestamp_ns", sample.sensorTimestampNs)
                        .put("age_ms", (nowUp - sample.receivedUptimeMs).coerceAtLeast(0L)),
                )
            }
        }
        root.put("sensors", sensorsObj)

        if (filter == null || "derived" in filter || "orientation" in filter) {
            computeDerived()?.let { d ->
                val derived = JSONObject()
                    .put("roll_rad", d.roll)
                    .put("pitch_rad", d.pitch)
                    .put("source", d.source)
                if (d.yaw != null) derived.put("yaw_rad", d.yaw)
                root.put("derived", derived)
            }
        }
        if (filter == null || "battery" in filter) {
            root.put("battery", batteryJson())
        }
        if (filter == null || "thermal" in filter) {
            root.put("thermal", thermalJson())
        }
        if (filter == null || "gnss" in filter || "location" in filter) {
            root.put("gnss", gnssJson())
        }
        return root
    }

    private fun computeDerived(): SensorMath.OrientationRad? {
        latest["rotation_vector"]?.let { rv ->
            SensorMath.eulerFromRotationVector(rv.values)?.let { return it }
        }
        val accel = latest["accelerometer"]?.values
        val mag = latest["magnetic_field"]?.values
        if (accel != null && mag != null && accel.size >= 3 && mag.size >= 3) {
            val r = FloatArray(9)
            val i = FloatArray(9)
            if (SensorManager.getRotationMatrix(r, i, accel, mag)) {
                val orient = FloatArray(3)
                SensorManager.getOrientation(r, orient)
                return SensorMath.OrientationRad(
                    roll = orient[2].toDouble(),
                    pitch = orient[1].toDouble(),
                    yaw = orient[0].toDouble(),
                    source = "accel_mag",
                )
            }
        }
        if (accel != null) {
            return SensorMath.tiltFromAccelerometer(accel)
        }
        return null
    }

    private fun touchDemand(waitIfColdMs: Long) {
        lastPollMs.set(SystemClock.elapsedRealtime())
        val wasListening = listening.get()
        if (!wasListening) {
            startHardwareListeners()
            if (waitIfColdMs > 0) {
                val hasAccel = descriptors.any { it.key == "accelerometer" }
                val deadline = SystemClock.elapsedRealtime() + waitIfColdMs
                while (SystemClock.elapsedRealtime() < deadline) {
                    val ready = if (hasAccel) latest.containsKey("accelerometer") else latest.isNotEmpty()
                    if (ready) break
                    runCatching { Thread.sleep(15) }
                }
            }
        }
        scheduleIdleCheck()
    }

    private fun scheduleIdleCheck() {
        mainHandler.removeCallbacks(idleShutdown)
        mainHandler.postDelayed(idleShutdown, IDLE_TIMEOUT_MS)
    }

    private fun maybeIdleStop() {
        if (activeStreams.get() > 0) {
            scheduleIdleCheck()
            return
        }
        val idleFor = SystemClock.elapsedRealtime() - lastPollMs.get()
        if (idleFor >= IDLE_TIMEOUT_MS) {
            stopHardwareListeners()
            onChanged()
        } else {
            mainHandler.postDelayed(idleShutdown, (IDLE_TIMEOUT_MS - idleFor).coerceAtLeast(1000L))
        }
    }

    private fun startHardwareListeners() {
        if (!enabled) return
        if (!listening.compareAndSet(false, true)) return
        val t = HandlerThread("sensor-bridge").also { it.start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        val periodUs = (1_000_000 / targetRateHz.coerceIn(1, 200)).coerceAtLeast(5_000)
        var registered = 0
        descriptors.forEach { d ->
            // Skip one-shot trigger sensors (e.g. significant motion) for continuous listener
            if (d.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT) return@forEach
            val requestedUs = if (d.minDelayUs > 0) maxOf(periodUs, d.minDelayUs) else SensorManager.SENSOR_DELAY_NORMAL
            val ok = runCatching {
                sensorManager.registerListener(listener, d.sensor, requestedUs, h)
            }.getOrDefault(false)
            if (ok) registered++
        }
        Log.i(TAG, "Registered $registered/${descriptors.size} sensors @ ${targetRateHz}Hz")
        onChanged()
    }

    private fun stopHardwareListeners() {
        if (!listening.compareAndSet(true, false)) return
        runCatching { sensorManager.unregisterListener(listener) }
        thread?.quitSafely()
        thread = null
        handler = null
        Log.i(TAG, "Stopped sensor listeners (idle or disabled)")
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val lm = locationManager ?: return
        if (!locationEnabled || !enabled || !hasLocationPermission()) return
        if (!locationListening.compareAndSet(false, true)) return
        mainHandler.post {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
                runCatching {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 1000L, 0f, locationListener, Looper.getMainLooper())
                    }
                }
            }
        }
    }

    private fun stopLocationUpdates() {
        if (!locationListening.compareAndSet(true, false)) return
        mainHandler.post {
            runCatching { locationManager?.removeUpdates(locationListener) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnownLocation(): Location? {
        val lm = locationManager ?: return null
        if (!locationEnabled || !hasLocationPermission()) return null
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    private fun discoverSensors(): List<SensorDescriptor> {
        val raw = runCatching { sensorManager.getSensorList(Sensor.TYPE_ALL) }.getOrDefault(emptyList())
        val usedKeys = HashSet<String>()
        val result = ArrayList<SensorDescriptor>(raw.size)
        // Prefer non-wakeup default sensors for canonical keys, then append remaining unique sensors.
        val sorted = raw.sortedWith(compareBy<Sensor> { it.isWakeUpSensor }.thenBy { it.type }.thenBy { it.name })
        for (sensor in sorted) {
            val base = SensorMath.canonicalSensorKey(sensor.type, sensor.name)
            val key = if (base !in usedKeys) {
                base
            } else {
                val suffix = if (sensor.isWakeUpSensor) "wakeup" else SensorMath.slugify(sensor.name)
                var candidate = "${base}_$suffix"
                var n = 2
                while (candidate in usedKeys) {
                    candidate = "${base}_${suffix}_${n++}"
                }
                candidate
            }
            usedKeys += key
            result += SensorDescriptor(
                key = key,
                sensor = sensor,
                type = sensor.type,
                name = sensor.name,
                vendor = sensor.vendor,
                maxRange = sensor.maximumRange,
                resolution = sensor.resolution,
                powerMa = sensor.power,
                minDelayUs = sensor.minDelay,
                maxDelayUs = sensor.maxDelay,
                reportingMode = sensor.reportingMode,
                wakeUp = sensor.isWakeUpSensor,
            )
        }
        return result
    }

    private fun reportingModeName(mode: Int): String = when (mode) {
        Sensor.REPORTING_MODE_CONTINUOUS -> "continuous"
        Sensor.REPORTING_MODE_ON_CHANGE -> "on_change"
        Sensor.REPORTING_MODE_ONE_SHOT -> "one_shot"
        Sensor.REPORTING_MODE_SPECIAL_TRIGGER -> "special_trigger"
        else -> "unknown"
    }

    private fun batteryStatusName(code: Int): String = when (code) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
        BatteryManager.BATTERY_STATUS_FULL -> "full"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
        else -> "unknown"
    }

    private fun pluggedName(code: Int): String = when (code) {
        BatteryManager.BATTERY_PLUGGED_AC -> "ac"
        BatteryManager.BATTERY_PLUGGED_USB -> "usb"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
        else -> "none"
    }

    private fun healthName(code: Int): String = when (code) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "good"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
        BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
        BatteryManager.BATTERY_HEALTH_COLD -> "cold"
        else -> "unknown"
    }

    private fun thermalStatusName(code: Int): String = when (code) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown"
    }

    companion object {
        private const val TAG = "SensorBridge"
        private const val IDLE_TIMEOUT_MS = 30_000L
    }
}
