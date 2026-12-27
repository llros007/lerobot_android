package com.leneo.ipdevices

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.materialswitch.MaterialSwitch
import com.leneo.ipdevices.camera.BuiltinCameraManager
import com.leneo.ipdevices.databinding.ActivityMainBinding
import com.leneo.ipdevices.hardware.HardwareControlManager
import com.leneo.ipdevices.model.BridgeSnapshot
import com.leneo.ipdevices.model.CameraInfo
import com.leneo.ipdevices.model.FeatureStatus
import com.leneo.ipdevices.model.SerialInfo
import com.leneo.ipdevices.util.BridgePrefs
import com.leneo.ipdevices.util.CameraPrefs
import com.leneo.ipdevices.util.NetworkUtils
import com.leneo.ipdevices.util.SerialPrefs

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private var service: BridgeService? = null
    private val baudRates = intArrayOf(9600, 115200, 230400, 460800, 921600, 1_000_000, 2_000_000, 4_000_000)
    private var updatingUi = false
    private var faceOn = false
    private var pcWritingActive = false
    private var latestDisplay = HardwareControlManager.DisplayState()
    private var lastBlinkSeq = 0L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            startBridge()
        }
    }

    private val optionalPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        render(service?.currentSnapshot())
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as BridgeService.LocalBinder).service()
            service?.snapshot?.observe(this@MainActivity) { render(it) }
            service?.pcWriting?.observe(this@MainActivity) {
                pcWritingActive = it == true
                applyDisplayState()
            }
            service?.displayState?.observe(this@MainActivity) { state ->
                latestDisplay = state ?: HardwareControlManager.DisplayState()
                applyDisplayState()
            }
            render(service?.currentSnapshot())
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.spinnerBaud.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            baudRates.map { if (it >= 1_000_000) "${it / 1_000_000}000000" else it.toString() },
        )
        binding.spinnerBaud.setSelection(baudRates.indexOf(1_000_000).coerceAtLeast(0))
        binding.spinnerBaud.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!updatingUi) service?.setBaud(baudRates[position])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.switchService.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            if (checked) ensurePermissionsAndStart() else stopBridge()
        }
        binding.btnRefresh.setOnClickListener { service?.refreshUsb() ?: ensurePermissionsAndStart() }
        binding.btnBattery.setOnClickListener { requestIgnoreBattery() }
        binding.switchBack.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            CameraPrefs.setFacingEnabled(this, "back", checked)
            service?.setFacingEnabled("back", checked)
        }
        binding.switchFront.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            CameraPrefs.setFacingEnabled(this, "front", checked)
            service?.setFacingEnabled("front", checked)
        }
        binding.blackoutView.setOnClickListener {
            service?.setDisplayMode("auto")
        }

        handleLaunchIntent(intent)
        renderLocal()
    }

    private var pendingDisplayMode: String? = null

    private fun handleLaunchIntent(launchIntent: Intent?) {
        val displayMode = launchIntent?.getStringExtra("display_mode")
        if (!displayMode.isNullOrBlank()) {
            pendingDisplayMode = displayMode
        }
        val shouldStart = launchIntent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
            launchIntent?.getBooleanExtra("autostart", false) == true ||
            BridgePrefs.startOnBoot(this)
        if (shouldStart) {
            ensurePermissionsAndStart()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (BridgeService.instance != null) {
            bindService(Intent(this, BridgeService::class.java), connection, Context.BIND_AUTO_CREATE)
            updatingUi = true
            binding.switchService.isChecked = true
            updatingUi = false
        }
    }

    override fun onStop() {
        super.onStop()
        runCatching { unbindService(connection) }
        service = null
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            startBridge()
        }
    }

    private fun startBridge() {
        val intent = Intent(this, BridgeService::class.java).apply {
            pendingDisplayMode?.let { putExtra("display_mode", it) }
        }
        pendingDisplayMode = null
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
            bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: RuntimeException) {
            updatingUi = true
            binding.switchService.isChecked = false
            updatingUi = false
            binding.txtStatus.text = getString(R.string.service_start_failed, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun stopBridge() {
        pcWritingActive = false
        latestDisplay = HardwareControlManager.DisplayState()
        applyDisplayState()
        runCatching { unbindService(connection) }
        service = null
        stopService(Intent(this, BridgeService::class.java))
        renderLocal()
    }

    private fun applyDisplayState() {
        val state = latestDisplay
        val showBlack = state.mode == "black"
        val showEyes = when (state.mode) {
            "eyes" -> true
            "dashboard", "black" -> false
            else -> pcWritingActive
        }
        val fullscreen = showEyes || showBlack
        binding.blackoutView.visibility = if (showBlack) View.VISIBLE else View.GONE
        binding.robotEyes.visibility = if (showEyes) View.VISIBLE else View.GONE
        binding.robotEyes.setExternalGaze(state.gazeX, state.gazeY)
        binding.robotEyes.setStatusText(state.statusText)
        if (state.blinkSeq != lastBlinkSeq) {
            lastBlinkSeq = state.blinkSeq
            binding.robotEyes.triggerBlink()
        }

        val lp = window.attributes
        val targetBrightness = state.brightness?.coerceIn(0f, 1f)
            ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (lp.screenBrightness != targetBrightness) {
            lp.screenBrightness = targetBrightness
            window.attributes = lp
        }

        val keepOn = state.keepScreenOn ?: showEyes
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (fullscreen != faceOn) {
            faceOn = fullscreen
            if (fullscreen) {
                if (Build.VERSION.SDK_INT >= 27) {
                    setShowWhenLocked(true)
                    setTurnScreenOn(true)
                }
                WindowCompat.setDecorFitsSystemWindows(window, false)
                val targetView = if (showBlack) binding.blackoutView else binding.robotEyes
                WindowInsetsControllerCompat(window, targetView).apply {
                    hide(WindowInsetsCompat.Type.systemBars())
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                if (Build.VERSION.SDK_INT >= 27) {
                    setShowWhenLocked(false)
                    setTurnScreenOn(false)
                }
                WindowCompat.setDecorFitsSystemWindows(window, true)
                WindowInsetsControllerCompat(window, binding.root).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun render(snap: BridgeSnapshot?) {
        if (snap == null) {
            renderLocal()
            return
        }
        updatingUi = true
        binding.switchService.isChecked = snap.running
        binding.txtStatus.text = buildStatus(snap)
        bindFacingSwitches(snap)
        fillFeatures(snap.features)
        val primaryIds = primaryFacingIds(snap.cameras)
        fillCameras(
            binding.listBuiltin,
            snap.cameras.filter { it.kind == "builtin" && it.id !in primaryIds },
            emptyHint = null,
        )
        fillCameras(
            binding.listUvc,
            snap.cameras.filter { it.kind == "uvc" },
            emptyHint = if (snap.features.uvcEnabled) getString(R.string.hint_not_detected) else getString(R.string.hint_module_disabled),
        )
        fillSerial(snap.serial, snap.features.serialEnabled)
        val idx = baudRates.indexOf(snap.serial.firstOrNull()?.baud ?: 1_000_000)
        if (idx >= 0) binding.spinnerBaud.setSelection(idx)
        updatingUi = false
    }

    private fun renderLocal() {
        val ips = NetworkUtils.ipv4Addresses(this).ifEmpty { listOf("127.0.0.1") }
        binding.txtStatus.text = getString(R.string.status_local_stopped, ips.joinToString())
        bindFacingSwitches(null)
        fillFeatures(
            FeatureStatus(
                uvcEnabled = BridgePrefs.uvcEnabled(this),
                serialEnabled = BridgePrefs.serialEnabled(this),
                sensorsEnabled = BridgePrefs.sensorsEnabled(this),
                audioEnabled = BridgePrefs.audioEnabled(this),
                controlsEnabled = BridgePrefs.controlsEnabled(this),
                locationEnabled = BridgePrefs.locationEnabled(this),
                startOnBoot = BridgePrefs.startOnBoot(this),
            ),
        )
        binding.listBuiltin.removeAllViews()
        binding.listUvc.removeAllViews()
        binding.listSerial.removeAllViews()
    }

    private fun fillFeatures(f: FeatureStatus) {
        val container = binding.listFeatures
        container.removeAllViews()
        val rows = listOf(
            Triple(
                "sensors",
                getString(R.string.feature_sensors_title, f.sensorCount),
                getString(if (f.sensorListening) R.string.feature_sensors_sub_active else R.string.feature_sensors_sub_idle),
            ) to f.sensorsEnabled,
            Triple("audio", getString(R.string.feature_audio_title), getString(R.string.feature_audio_sub)) to f.audioEnabled,
            Triple("controls", getString(R.string.feature_controls_title), getString(R.string.feature_controls_sub)) to f.controlsEnabled,
            Triple("location", getString(R.string.feature_location_title), getString(R.string.feature_location_sub)) to f.locationEnabled,
            Triple("uvc", getString(R.string.feature_uvc_title), getString(R.string.feature_uvc_sub)) to f.uvcEnabled,
            Triple("serial", getString(R.string.feature_serial_title), getString(R.string.feature_serial_sub)) to f.serialEnabled,
            Triple("start_on_boot", getString(R.string.feature_boot_title), getString(R.string.feature_boot_sub)) to f.startOnBoot,
        )
        rows.forEach { (meta, checked) ->
            val (key, title, subtitle) = meta
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(16, 12, 16, 12)
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.card))
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = title
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                textSize = 15f
            })
            textCol.addView(TextView(this).apply {
                text = subtitle
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                textSize = 12f
            })
            row.addView(textCol)
            row.addView(MaterialSwitch(this).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, isChecked ->
                    if (updatingUi) return@setOnCheckedChangeListener
                    if (isChecked) requestOptionalPermissionIfNeeded(key)
                    val svc = service
                    if (svc != null) {
                        svc.setFeatureEnabled(key, isChecked)
                    } else {
                        persistFeatureLocal(key, isChecked)
                        renderLocal()
                    }
                }
            })
            val itemLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 8 }
            container.addView(row, itemLp)
        }
    }

    private fun persistFeatureLocal(key: String, enabled: Boolean) {
        when (key) {
            "uvc" -> BridgePrefs.setUvcEnabled(this, enabled)
            "serial" -> BridgePrefs.setSerialEnabled(this, enabled)
            "sensors" -> BridgePrefs.setSensorsEnabled(this, enabled)
            "audio" -> BridgePrefs.setAudioEnabled(this, enabled)
            "controls" -> BridgePrefs.setControlsEnabled(this, enabled)
            "location" -> BridgePrefs.setLocationEnabled(this, enabled)
            "start_on_boot" -> BridgePrefs.setStartOnBoot(this, enabled)
        }
    }

    private fun requestOptionalPermissionIfNeeded(feature: String) {
        val perms = when (feature) {
            "audio" -> listOf(Manifest.permission.RECORD_AUDIO)
            "location" -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            else -> emptyList()
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            optionalPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun bindFacingSwitches(snap: BridgeSnapshot?) {
        val facings = BuiltinCameraManager.availableFacings(this)
        val previous = updatingUi
        updatingUi = true
        binding.switchBack.isEnabled = facings.contains("back")
        binding.switchFront.isEnabled = facings.contains("front")
        binding.switchBack.isChecked = CameraPrefs.backEnabled(this)
        binding.switchFront.isChecked = CameraPrefs.frontEnabled(this)
        val backOpen = snap?.cameras?.any { it.kind == "builtin" && it.facing == "back" && it.opened } == true
        val frontOpen = snap?.cameras?.any { it.kind == "builtin" && it.facing == "front" && it.opened } == true
        binding.txtBackPath.text = when {
            !facings.contains("back") -> getString(R.string.camera_back_not_found)
            !CameraPrefs.backEnabled(this) -> getString(R.string.camera_path_disabled, "/cam/back/mjpeg")
            backOpen -> getString(R.string.camera_path_streaming, "/cam/back/mjpeg")
            else -> getString(R.string.camera_path_on_demand, "/cam/back/mjpeg")
        }
        binding.txtFrontPath.text = when {
            !facings.contains("front") -> getString(R.string.camera_front_not_found)
            !CameraPrefs.frontEnabled(this) -> getString(R.string.camera_path_disabled, "/cam/front/mjpeg")
            frontOpen -> getString(R.string.camera_path_streaming, "/cam/front/mjpeg")
            else -> getString(R.string.camera_path_on_demand, "/cam/front/mjpeg")
        }
        updatingUi = previous
    }

    private fun primaryFacingIds(cameras: List<CameraInfo>): Set<String> {
        val back = cameras.firstOrNull { it.kind == "builtin" && it.facing == "back" }?.id
        val front = cameras.firstOrNull { it.kind == "builtin" && it.facing == "front" }?.id
        return setOfNotNull(back, front)
    }

    private fun buildStatus(snap: BridgeSnapshot): String {
        val ip = snap.ips.joinToString()
        val lines = mutableListOf(
            getString(if (snap.running) R.string.service_status_running else R.string.service_status_stopped),
            "IP: $ip",
            getString(R.string.status_console, "http://${snap.ips.first()}:${snap.httpPort}/"),
            "info: http://${snap.ips.first()}:${snap.httpPort}/info.json",
            getString(R.string.status_streams),
        )
        val host = "http://${snap.ips.first()}:${snap.httpPort}"
        val listedCams = if (landscape()) snap.cameras else snap.cameras.filter { it.opened }
        listedCams.forEach { cam ->
            val state = when {
                cam.error != null -> cam.error
                cam.opened -> getString(R.string.state_streaming)
                else -> getString(R.string.state_on_demand)
            }
            lines += "${cam.label} [$state]: $host${cam.path}"
        }
        val listedSerial = if (landscape()) snap.serial else snap.serial.filter { it.opened }
        listedSerial.forEach {
            val state = getString(if (it.opened) R.string.state_opened else R.string.state_waiting)
            val serial = it.serial.ifEmpty { "-" }
            lines += "${it.label} [$state] serial $serial VID:PID ${it.vid.toString(16)}:${it.pid.toString(16)} tcp://${snap.ips.first()}:${it.tcpPort} @ ${it.baud}"
        }
        snap.cameras.mapNotNull { it.error }.forEach { lines += getString(R.string.status_error, it) }
        snap.serial.mapNotNull { it.error }.forEach { lines += getString(R.string.status_error, it) }
        return lines.joinToString("\n")
    }

    private fun landscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun fillCameras(container: LinearLayout, cams: List<CameraInfo>, emptyHint: String? = getString(R.string.hint_not_detected)) {
        container.removeAllViews()
        if (cams.isEmpty()) {
            if (emptyHint != null) container.addView(hint(emptyHint))
            return
        }
        cams.forEach { cam ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(16, 12, 16, 12)
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.card))
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(TextView(this).apply {
                text = "${cam.label}\n${cam.path}" + (cam.error?.let { "\n$it" } ?: "")
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                layoutParams = lp
            })
            if (cam.kind == "builtin") {
                row.addView(MaterialSwitch(this).apply {
                    isChecked = cam.allowed
                    setOnCheckedChangeListener { _, checked ->
                        if (!updatingUi) service?.toggleBuiltin(cam.id, checked)
                    }
                })
            }
            val itemLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 8 }
            container.addView(row, itemLp)
        }
    }

    private fun fillSerial(items: List<SerialInfo>, enabled: Boolean = true) {
        binding.listSerial.removeAllViews()
        if (!enabled) {
            binding.listSerial.addView(hint(getString(R.string.hint_module_disabled)))
            return
        }
        if (items.isEmpty()) {
            binding.listSerial.addView(hint(getString(R.string.hint_no_serial)))
            return
        }
        val ports = SerialPrefs.PORTS
        items.forEach { s ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16, 12, 16, 12)
                setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.card))
            }
            val serialText = s.serial.ifEmpty { getString(R.string.serial_reading) }
            val stateText = getString(if (s.opened) R.string.state_opened else R.string.serial_waiting)
            row.addView(TextView(this).apply {
                text = "${s.label}\nserial $serialText\nVID:PID ${s.vid.toString(16)}:${s.pid.toString(16)}\n$stateText ${s.error ?: ""}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
            })
            val portRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 8, 0, 0)
            }
            portRow.addView(TextView(this).apply {
                text = getString(R.string.label_tcp_port)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
            })
            val spinner = Spinner(this)
            spinner.adapter = ArrayAdapter(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                ports.map { it.toString() },
            )
            val idx = ports.indexOf(s.tcpPort).coerceAtLeast(0)
            spinner.setSelection(idx)
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val port = ports[position]
                    if (!updatingUi && port != s.tcpPort) service?.setSerialTcpPort(s.id, port)
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            portRow.addView(spinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 12
            })
            row.addView(portRow)
            val itemLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 8 }
            binding.listSerial.addView(row, itemLp)
        }
    }

    private fun hint(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
        setPadding(8, 8, 8, 8)
    }

    private fun requestIgnoreBattery() {
        if (Build.VERSION.SDK_INT < 23) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }
    }
}
