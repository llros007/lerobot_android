package com.leneo.ipdevices.model

data class CameraInfo(
    val id: String,
    val kind: String,
    val label: String,
    val facing: String? = null,
    val opened: Boolean = false,
    val allowed: Boolean = true,
    val error: String? = null,
    val path: String,
)

data class SerialInfo(
    val id: String,
    val label: String,
    val vid: Int,
    val pid: Int,
    val serial: String,
    val tcpPort: Int,
    val baud: Int,
    val opened: Boolean = false,
    val error: String? = null,
)

data class FeatureStatus(
    val uvcEnabled: Boolean = true,
    val serialEnabled: Boolean = true,
    val sensorsEnabled: Boolean = true,
    val audioEnabled: Boolean = true,
    val controlsEnabled: Boolean = true,
    val locationEnabled: Boolean = false,
    val startOnBoot: Boolean = false,
    val sensorCount: Int = 0,
    val sensorListening: Boolean = false,
    val sensorRateHz: Int = 50,
    val torchOn: Boolean = false,
    val displayMode: String = "auto",
)

data class BridgeSnapshot(
    val running: Boolean,
    val httpPort: Int,
    val ips: List<String>,
    val cameras: List<CameraInfo>,
    val serial: List<SerialInfo>,
    val features: FeatureStatus = FeatureStatus(),
    val message: String = "",
)
