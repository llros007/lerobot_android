package com.leneo.ipdevices

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.MutableLiveData
import com.leneo.ipdevices.audio.AudioBridgeManager
import com.leneo.ipdevices.camera.BuiltinCameraManager
import com.leneo.ipdevices.camera.UsbUvcCameraManager
import com.leneo.ipdevices.hardware.HardwareControlManager
import com.leneo.ipdevices.model.BridgeSnapshot
import com.leneo.ipdevices.model.FeatureStatus
import com.leneo.ipdevices.net.FrameHub
import com.leneo.ipdevices.net.HttpBridgeServer
import com.leneo.ipdevices.net.HttpRequest
import com.leneo.ipdevices.net.HttpResponse
import com.leneo.ipdevices.sensor.SensorBridgeManager
import com.leneo.ipdevices.serial.UsbSerialManager
import com.leneo.ipdevices.util.BridgePrefs
import com.leneo.ipdevices.util.CameraPrefs
import com.leneo.ipdevices.util.NetworkUtils
import org.json.JSONArray
import org.json.JSONObject

class BridgeService : LifecycleService() {
    inner class LocalBinder : Binder() {
        fun service(): BridgeService = this@BridgeService
    }

    private val binder = LocalBinder()
    val snapshot = MutableLiveData<BridgeSnapshot>()
    val pcWriting = MutableLiveData(false)
    val displayState: MutableLiveData<HardwareControlManager.DisplayState>
        get() = hardware.displayState

    private val hub = FrameHub()
    private lateinit var builtin: BuiltinCameraManager
    private lateinit var uvc: UsbUvcCameraManager
    private lateinit var serial: UsbSerialManager
    private lateinit var sensors: SensorBridgeManager
    private lateinit var hardware: HardwareControlManager
    private lateinit var audio: AudioBridgeManager
    private var http: HttpBridgeServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val enabledBuiltin = linkedSetOf<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val closeTasks = HashMap<String, Runnable>()
    private val lastPcWriteMs = java.util.concurrent.atomic.AtomicLong(0)
    private var faceHoldQueued = false
    private var faceOpen = false
    private val hideFace = object : Runnable {
        override fun run() {
            if (SystemClock.uptimeMillis() - lastPcWriteMs.get() >= FACE_IDLE_MS) {
                faceOpen = false
                pcWriting.value = false
            } else {
                mainHandler.postDelayed(this, FACE_IDLE_MS)
            }
        }
    }
    @Volatile
    var running: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        builtin = BuiltinCameraManager(this, hub) { publishSnapshot() }
        uvc = UsbUvcCameraManager(this, hub) { publishSnapshot() }
        serial = UsbSerialManager(this, { publishSnapshot() }, { notePcWrite() })
        sensors = SensorBridgeManager(this) { publishSnapshot() }
        hardware = HardwareControlManager(this, builtin) { publishSnapshot() }
        audio = AudioBridgeManager(this) { publishSnapshot() }
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        startForegroundInternal()
        if (!running) {
            startBridge()
        }
        intent?.getStringExtra("display_mode")?.let { mode ->
            hardware.updateDisplay(mode = mode)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onDestroy() {
        stopBridge()
        instance = null
        super.onDestroy()
    }

    fun toggleBuiltin(cameraId: String, enable: Boolean) {
        if (enable) {
            enabledBuiltin += cameraId
        } else {
            enabledBuiltin -= cameraId
            builtin.close(cameraId)
        }
        publishSnapshot()
    }

    fun setDisplayMode(mode: String) {
        hardware.updateDisplay(mode = mode)
    }

    fun setFacingEnabled(facing: String, enable: Boolean) {
        CameraPrefs.setFacingEnabled(this, facing, enable)
        if (!enable) {
            builtin.listDevices().filter { it.facing == facing }.forEach { builtin.close(it.cameraId) }
        }
        publishSnapshot()
    }

    fun setFeatureEnabled(feature: String, enabled: Boolean) {
        when (feature) {
            "uvc" -> {
                BridgePrefs.setUvcEnabled(this, enabled)
                if (running) {
                    if (enabled) uvc.start() else uvc.stop()
                }
            }
            "serial" -> {
                BridgePrefs.setSerialEnabled(this, enabled)
                if (running) {
                    if (enabled) serial.start() else serial.stop()
                }
            }
            "sensors" -> {
                BridgePrefs.setSensorsEnabled(this, enabled)
                sensors.setEnabled(enabled)
            }
            "audio" -> {
                BridgePrefs.setAudioEnabled(this, enabled)
                audio.setEnabled(enabled)
                if (!enabled) audio.stop()
            }
            "controls" -> {
                BridgePrefs.setControlsEnabled(this, enabled)
                hardware.setEnabled(enabled)
                if (!enabled) hardware.stop()
            }
            "location" -> {
                BridgePrefs.setLocationEnabled(this, enabled)
                sensors.setLocationEnabled(enabled)
            }
            "start_on_boot" -> {
                BridgePrefs.setStartOnBoot(this, enabled)
            }
        }
        publishSnapshot()
    }

    fun setBaud(baud: Int) {
        serial.setBaud(baud)
        publishSnapshot()
    }

    fun setSerialTcpPort(deviceId: String, port: Int) {
        serial.setTcpPort(deviceId, port)
        publishSnapshot()
    }

    fun refreshUsb() {
        if (BridgePrefs.uvcEnabled(this)) uvc.requestPermissions()
        if (BridgePrefs.serialEnabled(this)) serial.scanAndOpen()
        publishSnapshot()
    }

    /** PC started pushing joint goals. The activity turns into the robot face. */
    fun notePcWrite() {
        lastPcWriteMs.set(SystemClock.uptimeMillis())
        if (faceHoldQueued) return
        faceHoldQueued = true
        mainHandler.post {
            faceHoldQueued = false
            if (!faceOpen) {
                faceOpen = true
                pcWriting.value = true
                openFace()
            }
            mainHandler.removeCallbacks(hideFace)
            mainHandler.postDelayed(hideFace, FACE_IDLE_MS)
        }
    }

    private fun openFace() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            )
        }
        runCatching { startActivity(intent) }
    }

    fun currentSnapshot(): BridgeSnapshot {
        val ips = NetworkUtils.ipv4Addresses(this)
        val uvcOn = BridgePrefs.uvcEnabled(this)
        val serialOn = BridgePrefs.serialEnabled(this)
        val cameras = builtin.infos() + if (uvcOn) uvc.infos() else emptyList()
        return BridgeSnapshot(
            running = running,
            httpPort = HttpBridgeServer.DEFAULT_PORT,
            ips = ips.ifEmpty { listOf("127.0.0.1") },
            cameras = cameras.map { cam ->
                cam.copy(allowed = when {
                    cam.kind != "builtin" -> true
                    cam.facing == "back" -> CameraPrefs.backEnabled(this)
                    cam.facing == "front" -> CameraPrefs.frontEnabled(this)
                    else -> enabledBuiltin.contains(cam.id)
                })
            },
            serial = if (serialOn) serial.infos() else emptyList(),
            features = FeatureStatus(
                uvcEnabled = uvcOn,
                serialEnabled = serialOn,
                sensorsEnabled = BridgePrefs.sensorsEnabled(this),
                audioEnabled = BridgePrefs.audioEnabled(this),
                controlsEnabled = BridgePrefs.controlsEnabled(this),
                locationEnabled = BridgePrefs.locationEnabled(this),
                startOnBoot = BridgePrefs.startOnBoot(this),
                sensorCount = sensors.sensorCount(),
                sensorListening = sensors.isListening(),
                sensorRateHz = sensors.targetRateHz,
                torchOn = hardware.torchOn,
                displayMode = (hardware.displayState.value ?: HardwareControlManager.DisplayState()).mode,
            ),
            message = getString(if (running) R.string.service_status_started else R.string.service_status_stopped),
        )
    }

    private fun startBridge() {
        running = true
        // Hold for the whole service lifetime so ColorOS/Hans cannot freeze the
        // process while LAN clients (LeRobot) talk to HTTP/serial without adb.
        acquireWifiLock()
        acquireCpuLock()
        hub.addDemandListener(deviceDemandListener)
        builtin.configure(
            width = BridgePrefs.cameraWidth(this),
            height = BridgePrefs.cameraHeight(this),
            fps = BridgePrefs.cameraFps(this),
            quality = BridgePrefs.jpegQuality(this),
            format = BridgePrefs.cameraFormat(this),
            reopenIfNeeded = false,
        )
        builtin.start()
        enabledBuiltin.clear()
        sensors.start(
            enabled = BridgePrefs.sensorsEnabled(this),
            locationEnabled = BridgePrefs.locationEnabled(this),
            rateHz = BridgePrefs.sensorRateHz(this),
        )
        hardware.setEnabled(BridgePrefs.controlsEnabled(this))
        audio.setEnabled(BridgePrefs.audioEnabled(this))
        if (BridgePrefs.uvcEnabled(this)) uvc.start()
        if (BridgePrefs.serialEnabled(this)) serial.start()
        http = HttpBridgeServer(
            port = HttpBridgeServer.DEFAULT_PORT,
            hub = hub,
            indexHtml = { dashboardHtml() },
            infoJson = { infoJson() },
            resolveStream = { resolveStream(it) },
            extraRoute = { req, resp -> handleExtraRoute(req, resp) },
        ).also { it.start() }
        publishSnapshot()
    }

    private fun stopBridge() {
        running = false
        faceOpen = false
        mainHandler.removeCallbacks(hideFace)
        pcWriting.value = false
        http?.stop()
        http = null
        closeTasks.values.forEach { mainHandler.removeCallbacks(it) }
        closeTasks.clear()
        sensors.stop()
        audio.stop()
        hardware.stop()
        builtin.stop()
        uvc.stop()
        serial.stop()
        hub.removeDemandListener(deviceDemandListener)
        releaseLocks()
        publishSnapshot()
    }

    private fun handleExtraRoute(req: HttpRequest, resp: HttpResponse): Boolean {
        return when (req.path) {
            "/config" -> {
                handleConfig(req, resp)
                true
            }
            "/cam/config" -> {
                handleCameraConfig(req, resp)
                true
            }
            "/sensors/list" -> {
                if (!BridgePrefs.sensorsEnabled(this)) {
                    resp.writeJson(403, errorJson("sensors_disabled"))
                } else {
                    resp.writeJson(200, sensors.catalogJson())
                }
                true
            }
            "/sensors" -> {
                if (!BridgePrefs.sensorsEnabled(this)) {
                    resp.writeJson(403, errorJson("sensors_disabled"))
                } else {
                    req.query["rate"]?.toIntOrNull()?.let { sensors.setRateHz(it) }
                    req.query["location"]?.let { parseBool(it) }?.let { sensors.setLocationEnabled(it) }
                    val filter = req.query["filter"]?.split(',')
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        ?.toSet()
                    resp.writeJson(200, sensors.snapshotJson(filter = filter))
                }
                true
            }
            "/sensors/stream" -> {
                if (!BridgePrefs.sensorsEnabled(this)) {
                    resp.writeJson(403, errorJson("sensors_disabled"))
                } else {
                    handleSensorStream(req, resp)
                }
                true
            }
            "/torch" -> {
                if (!BridgePrefs.controlsEnabled(this)) {
                    resp.writeJson(403, errorJson("controls_disabled"))
                } else {
                    handleTorch(req, resp)
                }
                true
            }
            "/vibrate" -> {
                if (!BridgePrefs.controlsEnabled(this)) {
                    resp.writeJson(403, errorJson("controls_disabled"))
                } else {
                    handleVibrate(req, resp)
                }
                true
            }
            "/display", "/eyes" -> {
                if (!BridgePrefs.controlsEnabled(this)) {
                    resp.writeJson(403, errorJson("controls_disabled"))
                } else {
                    handleDisplay(req, resp)
                }
                true
            }
            "/audio/mic.wav" -> {
                if (!BridgePrefs.audioEnabled(this)) {
                    resp.writeJson(403, errorJson("audio_disabled"))
                } else {
                    handleMicStream(req, resp, wav = true)
                }
                true
            }
            "/audio/mic.pcm" -> {
                if (!BridgePrefs.audioEnabled(this)) {
                    resp.writeJson(403, errorJson("audio_disabled"))
                } else {
                    handleMicStream(req, resp, wav = false)
                }
                true
            }
            "/audio/play" -> {
                if (!BridgePrefs.audioEnabled(this)) {
                    resp.writeJson(403, errorJson("audio_disabled"))
                } else {
                    handleAudioPlay(req, resp)
                }
                true
            }
            "/audio/volume" -> {
                if (!BridgePrefs.audioEnabled(this)) {
                    resp.writeJson(403, errorJson("audio_disabled"))
                } else {
                    handleAudioVolume(req, resp)
                }
                true
            }
            "/audio/tts" -> {
                if (!BridgePrefs.audioEnabled(this)) {
                    resp.writeJson(403, errorJson("audio_disabled"))
                } else {
                    handleAudioTts(req, resp)
                }
                true
            }
            else -> false
        }
    }

    private fun handleConfig(req: HttpRequest, resp: HttpResponse) {
        val params = mergeParams(req)
        if (params.isNotEmpty()) {
            params["uvc"]?.let { parseBool(it) }?.let { setFeatureEnabled("uvc", it) }
            params["serial"]?.let { parseBool(it) }?.let { setFeatureEnabled("serial", it) }
            params["sensors"]?.let { parseBool(it) }?.let { setFeatureEnabled("sensors", it) }
            params["audio"]?.let { parseBool(it) }?.let { setFeatureEnabled("audio", it) }
            params["controls"]?.let { parseBool(it) }?.let { setFeatureEnabled("controls", it) }
            params["location"]?.let { parseBool(it) }?.let { setFeatureEnabled("location", it) }
            params["start_on_boot"]?.let { parseBool(it) }?.let { setFeatureEnabled("start_on_boot", it) }
            params["back_camera"]?.let { parseBool(it) }?.let { setFacingEnabled("back", it) }
            params["front_camera"]?.let { parseBool(it) }?.let { setFacingEnabled("front", it) }
            params["sensor_rate_hz"]?.toIntOrNull()?.let { hz ->
                BridgePrefs.setSensorRateHz(this, hz)
                sensors.setRateHz(hz)
            }
            val camW = params["cam_width"]?.toIntOrNull() ?: params["camera_width"]?.toIntOrNull()
            val camH = params["cam_height"]?.toIntOrNull() ?: params["camera_height"]?.toIntOrNull()
            val camFps = params["cam_fps"]?.toIntOrNull() ?: params["camera_fps"]?.toIntOrNull()
            val camQ = params["cam_quality"]?.toIntOrNull() ?: params["jpeg_quality"]?.toIntOrNull()
            val camFmt = params["cam_format"] ?: params["camera_format"]
            if (camW != null || camH != null || camFps != null || camQ != null || camFmt != null) {
                BridgePrefs.setCameraConfig(this, camW, camH, camFps, camQ, camFmt)
                builtin.configure(camW, camH, camFps, camQ, camFmt)
            }
            publishSnapshot()
        }
        resp.writeJson(200, BridgePrefs.toJson(this).toString(2))
    }

    private fun handleCameraConfig(req: HttpRequest, resp: HttpResponse) {
        val params = mergeParams(req)
        val w = params["width"]?.toIntOrNull()
        val h = params["height"]?.toIntOrNull()
        val fps = params["fps"]?.toIntOrNull()
        val quality = params["quality"]?.toIntOrNull()
        val format = params["format"]
        val aeLock = params["ae_lock"]?.let { parseBool(it) }
        val ev = params["ev"]?.toIntOrNull() ?: params["exposure"]?.toIntOrNull()
        val persist = parseBool(params["persist"]) ?: false
        if (w != null || h != null || fps != null || quality != null || format != null || aeLock != null || ev != null) {
            builtin.configure(
                width = w,
                height = h,
                fps = fps,
                quality = quality,
                format = format,
                aeLock = aeLock,
                exposureComp = ev,
            )
            if (persist) {
                BridgePrefs.setCameraConfig(this, w, h, fps, quality, format)
            }
            publishSnapshot()
        }
        resp.writeJson(
            200,
            JSONObject()
                .put("width", builtin.targetWidth)
                .put("height", builtin.targetHeight)
                .put("fps", builtin.targetFps)
                .put("quality", builtin.jpegQuality)
                .put("format", builtin.streamFormat)
                .put("ae_lock", builtin.aeLock)
                .put("ev", builtin.exposureComp)
                .toString(2),
        )
    }

    private fun handleSensorStream(req: HttpRequest, resp: HttpResponse) {
        val hz = (req.query["hz"]?.toIntOrNull() ?: sensors.targetRateHz).coerceIn(1, 100)
        val format = req.query["format"] ?: "ndjson"
        val filter = req.query["filter"]?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
        req.query["rate"]?.toIntOrNull()?.let { sensors.setRateHz(it) }
        req.query["location"]?.let { parseBool(it) }?.let { sensors.setLocationEnabled(it) }
        resp.disableTimeout()
        sensors.stream(
            out = resp.output,
            hz = hz,
            format = format,
            filter = filter,
            isRunning = { resp.serverRunning && running && BridgePrefs.sensorsEnabled(this) },
        )
    }

    private fun handleTorch(req: HttpRequest, resp: HttpResponse) {
        val params = mergeParams(req)
        val rawOn = params["on"] ?: params["state"]
        val result: Result<Boolean> = when {
            rawOn == null -> Result.success(hardware.torchOn)
            rawOn.equals("toggle", ignoreCase = true) -> hardware.toggleTorch()
            else -> {
                val flag = parseBool(rawOn)
                if (flag == null) {
                    resp.writeJson(400, errorJson("invalid_on_param"))
                    return
                }
                hardware.setTorch(flag)
            }
        }
        result.fold(
            onSuccess = { on ->
                resp.writeJson(
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("available", hardware.hasFlash())
                        .put("torch_on", on)
                        .toString(2),
                )
            },
            onFailure = { err ->
                resp.writeJson(500, errorJson(err.message ?: "torch_error"))
            },
        )
    }

    private fun handleVibrate(req: HttpRequest, resp: HttpResponse) {
        val params = mergeParams(req)
        val ms = params["ms"]?.toLongOrNull() ?: params["duration_ms"]?.toLongOrNull() ?: 200L
        val amp = params["amp"]?.toIntOrNull() ?: params["amplitude"]?.toIntOrNull() ?: -1
        hardware.vibrate(durationMs = ms, amplitude = amp).fold(
            onSuccess = {
                resp.writeJson(
                    200,
                    JSONObject().put("ok", true).put("duration_ms", ms.coerceIn(10L, 10_000L)).toString(2),
                )
            },
            onFailure = { err ->
                resp.writeJson(500, errorJson(err.message ?: "vibrate_error"))
            },
        )
    }

    private fun handleDisplay(req: HttpRequest, resp: HttpResponse) {
        val params = mergeParams(req)
        val hasEyeCmd = params.containsKey("gaze_x") || params.containsKey("gaze_y") ||
            params.containsKey("x") || params.containsKey("y") || params.containsKey("blink")
        val defaultMode = if (req.path == "/eyes" && hasEyeCmd) {
            params["mode"] ?: "eyes"
        } else {
            params["mode"]
        }
        if (params.isNotEmpty()) {
            val clearGaze = parseBool(params["clear_gaze"]) == true || params["gaze"] == "auto"
            val clearText = parseBool(params["clear_text"]) == true
            val stateObj = hardware.updateDisplay(
                mode = defaultMode,
                brightness = params["brightness"]?.toFloatOrNull(),
                keepScreenOn = params["keep_screen_on"]?.let { parseBool(it) },
                statusText = params["text"] ?: params["status"],
                clearStatusText = clearText,
                gazeX = params["gaze_x"]?.toFloatOrNull() ?: params["x"]?.toFloatOrNull(),
                gazeY = params["gaze_y"]?.toFloatOrNull() ?: params["y"]?.toFloatOrNull(),
                clearGaze = clearGaze,
                blink = parseBool(params["blink"]) == true,
            )
            if (stateObj.mode == "eyes" || stateObj.mode == "black") {
                mainHandler.post { openFace() }
            }
        }
        resp.writeJson(200, hardware.statusJson().getJSONObject("display").toString(2))
    }

    private fun handleMicStream(req: HttpRequest, resp: HttpResponse, wav: Boolean) {
        if (!audio.hasRecordPermission()) {
            resp.writeJson(403, errorJson("record_audio_permission_missing"))
            return
        }
        val rate = (req.query["rate"]?.toIntOrNull() ?: 16_000).coerceIn(8_000, 48_000)
        val channels = (req.query["channels"]?.toIntOrNull() ?: 1).coerceIn(1, 2)
        val source = req.query["source"] ?: "mic"
        resp.disableTimeout()
        audio.streamMic(
            out = resp.output,
            sampleRate = rate,
            channels = channels,
            asWav = wav,
            sourceName = source,
            isRunning = { resp.serverRunning && running && BridgePrefs.audioEnabled(this) },
        ).onFailure { err ->
            resp.writeJson(500, errorJson(err.message ?: "mic_stream_error"))
        }
    }

    private fun handleAudioPlay(req: HttpRequest, resp: HttpResponse) {
        if (req.method != "POST" && req.method != "PUT") {
            resp.writeJson(405, errorJson("use_post_with_wav_or_pcm_body"))
            return
        }
        resp.disableTimeout()
        val rate = (req.query["rate"]?.toIntOrNull() ?: 16_000).coerceIn(8_000, 48_000)
        val channels = (req.query["channels"]?.toIntOrNull() ?: 1).coerceIn(1, 2)
        audio.playStream(
            rawInput = req.input,
            contentLength = req.contentLength ?: -1L,
            defaultRate = rate,
            defaultChannels = channels,
        ).fold(
            onSuccess = { obj -> resp.writeJson(200, obj.toString(2)) },
            onFailure = { err -> resp.writeJson(500, errorJson(err.message ?: "audio_play_error")) },
        )
    }

    private fun handleAudioVolume(req: HttpRequest, resp: HttpResponse) {
        val params = mergeParams(req)
        val raw = params["level"]?.toFloatOrNull() ?: params["pct"]?.toFloatOrNull() ?: params["volume"]?.toFloatOrNull()
        val obj = if (raw != null) {
            val normalized = if (raw > 1.0f) raw / 100.0f else raw
            audio.setVolume(normalized)
        } else {
            audio.statusJson()
        }
        resp.writeJson(200, obj.toString(2))
    }

    private fun handleAudioTts(req: HttpRequest, resp: HttpResponse) {
        val params = mergeParams(req)
        val text = params["text"] ?: params["say"] ?: ""
        audio.speak(
            text = text,
            lang = params["lang"],
            rate = params["rate"]?.toFloatOrNull() ?: 1.0f,
            pitch = params["pitch"]?.toFloatOrNull() ?: 1.0f,
        ).fold(
            onSuccess = {
                resp.writeJson(200, JSONObject().put("ok", true).put("text", text).toString(2))
            },
            onFailure = { err ->
                resp.writeJson(400, errorJson(err.message ?: "tts_error"))
            },
        )
    }

    private fun mergeParams(req: HttpRequest): Map<String, String> {
        val out = LinkedHashMap<String, String>(req.query)
        if (req.method == "POST" || req.method == "PUT") {
            val ct = req.headers["content-type"].orEmpty().lowercase()
            val body = req.readBodyText().trim()
            if (body.isNotEmpty()) {
                if (ct.contains("json") || body.startsWith("{")) {
                    runCatching {
                        val obj = JSONObject(body)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = obj.opt(k)
                            if (v != null && v != JSONObject.NULL) {
                                out[k] = v.toString()
                            }
                        }
                    }
                } else if (ct.contains("form-urlencoded")) {
                    out.putAll(com.leneo.ipdevices.net.HttpRequestParser.parseQuery(body))
                }
            }
        }
        return out
    }

    private fun parseBool(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> null
    }

    private fun errorJson(code: String): String =
        JSONObject().put("ok", false).put("error", code).toString(2)

    private fun resolveStream(path: String): String? {
        val p = path.trimEnd('/')
        when (p) {
            "/video/mjpeg", "/video", "/stream", "/cam/mjpeg" -> {
                builtin.backCameraId()?.takeIf { isBuiltinAllowed(it) }?.let { return "cam/$it" }
                builtin.listDevices().firstOrNull { isBuiltinAllowed(it.cameraId) }?.let { return "cam/${it.cameraId}" }
                if (BridgePrefs.uvcEnabled(this)) uvc.firstOpenedId()?.let { return "uvc/$it" }
                return null
            }
            "/uvc/mjpeg", "/usb/mjpeg", "/usbcam/mjpeg" -> {
                if (!BridgePrefs.uvcEnabled(this)) return null
                return uvc.firstOpenedId()?.let { "uvc/$it" } ?: "uvc/first"
            }
        }
        val cam = Regex("^/cam/([^/]+)").find(p)
        if (cam != null) {
            val id = cam.groupValues[1]
            val resolved = builtin.resolveAlias(id) ?: id
            if (!isBuiltinAllowed(resolved)) return null
            return "cam/$resolved"
        }
        val uvcMatch = Regex("^/uvc/([^/]+)").find(p)
        if (uvcMatch != null) {
            if (!BridgePrefs.uvcEnabled(this)) return null
            return "uvc/${uvcMatch.groupValues[1]}"
        }
        return null
    }

    private fun infoJson(): String {
        val snap = currentSnapshot()
        val root = JSONObject()
        root.put("service", "leneo-ip-devices")
        root.put("httpPort", snap.httpPort)
        root.put("ips", JSONArray(snap.ips))
        root.put(
            "device",
            JSONObject()
                .put("manufacturer", Build.MANUFACTURER)
                .put("model", Build.MODEL)
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList())),
        )
        val cams = JSONArray()
        snap.cameras.forEach { cam ->
            cams.put(
                JSONObject()
                    .put("id", cam.id)
                    .put("kind", cam.kind)
                    .put("label", cam.label)
                    .put("facing", cam.facing ?: JSONObject.NULL)
                    .put("opened", cam.opened)
                    .put("error", cam.error ?: JSONObject.NULL)
                    .put("mjpeg", httpUrl(snap, cam.path))
                    .put("snapshot", httpUrl(snap, cam.path.replace("/mjpeg", "/snapshot"))),
            )
        }
        root.put("cameras", cams)
        val serialArr = JSONArray()
        snap.serial.forEach { s ->
            serialArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("label", s.label)
                    .put("serial", s.serial)
                    .put("vid", s.vid)
                    .put("pid", s.pid)
                    .put("tcp", "tcp://${snap.ips.first()}:${s.tcpPort}")
                    .put("baud", s.baud)
                    .put("opened", s.opened)
                    .put("error", s.error ?: JSONObject.NULL),
            )
        }
        root.put("serial", serialArr)
        root.put("features", BridgePrefs.toJson(this)
            .put("back_camera", CameraPrefs.backEnabled(this))
            .put("front_camera", CameraPrefs.frontEnabled(this)))
        root.put(
            "sensors",
            JSONObject()
                .put("enabled", snap.features.sensorsEnabled)
                .put("count", snap.features.sensorCount)
                .put("listening", snap.features.sensorListening)
                .put("rateHz", snap.features.sensorRateHz)
                .put("listUrl", httpUrl(snap, "/sensors/list"))
                .put("snapshotUrl", httpUrl(snap, "/sensors"))
                .put("streamUrl", httpUrl(snap, "/sensors/stream")),
        )
        root.put(
            "audio",
            JSONObject()
                .put("enabled", snap.features.audioEnabled)
                .put("hasRecordPermission", audio.hasRecordPermission())
                .put("micWavUrl", httpUrl(snap, "/audio/mic.wav"))
                .put("micPcmUrl", httpUrl(snap, "/audio/mic.pcm"))
                .put("playUrl", httpUrl(snap, "/audio/play"))
                .put("volumeUrl", httpUrl(snap, "/audio/volume"))
                .put("ttsUrl", httpUrl(snap, "/audio/tts")),
        )
        root.put(
            "controls",
            hardware.statusJson()
                .put("torchUrl", httpUrl(snap, "/torch"))
                .put("vibrateUrl", httpUrl(snap, "/vibrate"))
                .put("displayUrl", httpUrl(snap, "/display"))
                .put("eyesUrl", httpUrl(snap, "/eyes")),
        )
        root.put("configUrl", httpUrl(snap, "/config"))
        root.put("cameraConfigUrl", httpUrl(snap, "/cam/config"))
        return root.toString(2)
    }

    private fun dashboardHtml(): String {
        val snap = currentSnapshot()
        val ip = snap.ips.firstOrNull() ?: "127.0.0.1"
        val camRows = snap.cameras.joinToString("") { cam ->
            val url = httpUrl(snap, cam.path)
            val st = getString(if (cam.opened) R.string.state_opened else R.string.state_closed)
            """
            <div class="card">
              <h3>${escape(cam.label)}</h3>
              <p>${escape(getString(R.string.html_status_label, st))} ${escape(cam.error ?: "")}</p>
              <p><a href="${cam.path}">${escape(url)}</a></p>
            </div>
            """.trimIndent()
        }
        val serialRows = snap.serial.joinToString("") { s ->
            val st = getString(if (s.opened) R.string.state_opened else R.string.state_closed)
            """
            <div class="card">
              <h3>${escape(s.label)}</h3>
              <p>serial ${escape(s.serial.ifEmpty { "-" })} · TCP ${ip}:${s.tcpPort} @ ${s.baud} ${escape(st)}</p>
              <pre>socat pty,link=/tmp/ttyAndroid,raw,echo=0 tcp:$ip:${s.tcpPort}</pre>
            </div>
            """.trimIndent()
        }
        val sensorState = getString(if (snap.features.sensorsEnabled) R.string.state_enabled else R.string.state_disabled)
        return """
            <!doctype html>
            <html lang="${getString(R.string.html_lang)}">
            <head>
              <meta charset="utf-8"/>
              <meta name="viewport" content="width=device-width, initial-scale=1"/>
              <title>${escape(getString(R.string.app_title))}</title>
              <style>
                body { font-family: sans-serif; background:#0b1220; color:#e8eef7; margin:0; padding:24px; }
                a { color:#3ddc97; margin-right: 12px; }
                .card { background:#151d2e; border-radius:12px; padding:16px; margin:12px 0; }
                img { max-width:100%; background:#000; }
                pre { white-space:pre-wrap; background:#0b1220; padding:8px; }
              </style>
            </head>
            <body>
              <h1>${escape(getString(R.string.app_title))}</h1>
              <p>HTTP :${snap.httpPort} &nbsp; IP: ${snap.ips.joinToString()}</p>
              <p>
                <a href="/info.json">info.json</a>
                <a href="/config">config</a>
                <a href="/cam/config">cam/config</a>
              </p>
              <h2>${escape(getString(R.string.html_cameras))}</h2>
              $camRows
              <h2>${escape(getString(R.string.html_sensors, snap.features.sensorCount))}</h2>
              <div class="card">
                <p>${escape(getString(R.string.html_status_label, sensorState))}</p>
                <p>
                  <a href="/sensors/list">/sensors/list</a>
                  <a href="/sensors">/sensors</a>
                  <a href="/sensors/stream?hz=20">/sensors/stream</a>
                </p>
              </div>
              <h2>${escape(getString(R.string.html_audio_controls))}</h2>
              <div class="card">
                <p>
                  <a href="/audio/mic.wav">/audio/mic.wav</a>
                  <a href="/audio/volume">/audio/volume</a>
                  <a href="/torch?on=toggle">/torch?on=toggle</a>
                  <a href="/vibrate?ms=150">/vibrate?ms=150</a>
                  <a href="/display">/display</a>
                </p>
              </div>
              <h2>${escape(getString(R.string.html_serial))}</h2>
              $serialRows
            </body>
            </html>
        """.trimIndent()
    }

    private fun httpUrl(snap: BridgeSnapshot, path: String): String {
        val ip = snap.ips.firstOrNull() ?: "127.0.0.1"
        return "http://$ip:${snap.httpPort}$path"
    }

    private fun escape(value: String): String =
        value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun publishSnapshot() {
        snapshot.postValue(currentSnapshot())
    }

    private fun startForegroundInternal() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.service_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_running))
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            var types = 0
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (Build.VERSION.SDK_INT >= 34) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            if (types != 0) {
                startForeground(NOTIFY_ID, notification, types)
            } else {
                startForeground(NOTIFY_ID, notification)
            }
        } else {
            startForeground(NOTIFY_ID, notification)
        }
    }

    private val deviceDemandListener: (String, Boolean) -> Unit = { streamId, active ->
        mainHandler.post {
            if (active) {
                closeTasks.remove(streamId)?.let { mainHandler.removeCallbacks(it) }
                openForStream(streamId)
            } else {
                val task = Runnable {
                    if (!hub.hasViewer(streamId)) closeForStream(streamId)
                }
                closeTasks[streamId] = task
                mainHandler.postDelayed(task, IDLE_CLOSE_MS)
            }
        }
    }

    private fun openForStream(streamId: String) {
        when {
            streamId.startsWith("cam/") -> {
                val id = streamId.removePrefix("cam/")
                val cameraId = builtin.resolveAlias(id) ?: id
                if (!isBuiltinAllowed(cameraId)) return
                // Close any other builtin camera that is currently idle (no active viewers)
                // so single-ISP devices can switch between back/front without waiting for IDLE_CLOSE_MS.
                builtin.listDevices().forEach { other ->
                    if (other.cameraId != cameraId && builtin.isOpen(other.cameraId)) {
                        if (!hasViewerForCamera(other.cameraId, other.facing)) {
                            builtin.close(other.cameraId)
                        }
                    }
                }
                builtin.open(cameraId)
            }
            streamId.startsWith("uvc/") -> {
                if (!BridgePrefs.uvcEnabled(this)) return
                val token = streamId.removePrefix("uvc/")
                uvc.resolveDeviceId(token)?.let { uvc.openPreview(it) }
            }
        }
    }

    private fun hasViewerForCamera(cameraId: String, facing: String): Boolean {
        val ids = mutableListOf("cam/$cameraId")
        if (facing == "front" || facing == "back") ids += "cam/$facing"
        return hub.hasViewer(*ids.toTypedArray())
    }

    private fun closeForStream(streamId: String) {
        when {
            streamId.startsWith("cam/") -> {
                val id = streamId.removePrefix("cam/")
                val cameraId = builtin.resolveAlias(id) ?: id
                val facing = builtin.listDevices().firstOrNull { it.cameraId == cameraId }?.facing ?: ""
                if (!hasViewerForCamera(cameraId, facing)) {
                    builtin.close(cameraId)
                }
            }
            streamId.startsWith("uvc/") -> {
                val token = streamId.removePrefix("uvc/")
                val deviceId = uvc.resolveDeviceId(token) ?: return
                if (!hub.hasViewer("uvc/$deviceId", "uvc/first")) {
                    uvc.closePreview(deviceId)
                }
            }
        }
        publishSnapshot()
    }

    private fun isBuiltinAllowed(cameraId: String): Boolean {
        val facing = builtin.listDevices().firstOrNull { it.cameraId == cameraId }?.facing
        return when (facing) {
            "back" -> CameraPrefs.backEnabled(this)
            "front" -> CameraPrefs.frontEnabled(this)
            else -> enabledBuiltin.contains(cameraId)
        }
    }

    private fun anyCameraOpen(): Boolean =
        builtin.infos().any { it.opened } || uvc.infos().any { it.opened }

    private fun acquireCpuLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ipdevices:cpu").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "ipdevices:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWifiLock() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun releaseCpuLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun releaseLocks() {
        releaseCpuLock()
        releaseWifiLock()
    }

    companion object {
        private const val CHANNEL_ID = "bridge"
        private const val NOTIFY_ID = 7
        // Keep UVC/builtin warm between record reconnects; cold UVC open is multi-second.
        private const val IDLE_CLOSE_MS = 60_000L
        private const val FACE_IDLE_MS = 1_500L
        @Volatile
        var instance: BridgeService? = null
            private set
    }
}
