/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
@file:Suppress("DEPRECATION")

package com.leshoraa.fiorcam.model

import android.hardware.Camera

enum class CameraMode { VIDEO, PHOTO, PRO }

enum class FlashMode { OFF, AUTO, ON }

enum class EisMode(val label: String) {
    OFF("EIS OFF"),
    STANDARD("EIS ON"),
    GYRO("GYRO")
}

enum class DeviceOrientation(val uiRotationDeg: Float, val isLandscape: Boolean) {
    PORTRAIT(0f, false),
    LANDSCAPE_LEFT(90f, true),
    LANDSCAPE_RIGHT(-90f, true)
}

enum class VideoQuality(val label: String, val maxWidth: Int) {
    Q480P("480p 30", 640),
    Q720P("720p 30", 1280),
    Q1080P("1080p 30", 1920);

    fun resolutionOnly(): String = label.substringBefore(" ")
}

enum class GuideMode(val label: String) {
    OFF("OFF"),
    RULE_OF_THIRDS("3x3"),
    GOLDEN_RATIO("Phi"),
    GOLDEN_SPIRAL("Spiral"),
    LEADING_LINES("Lines"),
    CINEMA("Cinema"),
    SQUARE("1:1")
}

enum class ZoomSpeed(
    val label: String,
    val previewDurationMs: Long,
    val recordingDurationMs: Long,
    val dragFollowFactor: Float
) {
    MS_180("180ms", 180L, 240L, 0.28f),
    MS_260("260ms", 260L, 320L, 0.20f),
    MS_340("Default", 340L, 400L, 0.14f),
    MS_460("460ms", 460L, 520L, 0.10f),
    MS_620("620ms", 620L, 680L, 0.07f);

    fun durationMs(isRecording: Boolean): Long =
        if (isRecording) recordingDurationMs else previewDurationMs
}

enum class WhiteBalancePreset(val cameraValue: String, val label: String) {
    AUTO(Camera.Parameters.WHITE_BALANCE_AUTO, "WB AUTO"),
    DAYLIGHT(Camera.Parameters.WHITE_BALANCE_DAYLIGHT, "WB DAY"),
    CLOUDY(Camera.Parameters.WHITE_BALANCE_CLOUDY_DAYLIGHT, "WB CLOUD"),
    WARM(Camera.Parameters.WHITE_BALANCE_INCANDESCENT, "WB WARM");

    fun next(): WhiteBalancePreset {
        val entries = values()
        return entries[(ordinal + 1) % entries.size]
    }
}

/**
 * CameraState - Authoritative session configuration shared across MVC layers.
 *
 * Kept mutable on the main thread; hardware threads read snapshots passed as
 * explicit parameters to avoid unsynchronized cross-thread mutations.
 */
class CameraState {
    var mode: CameraMode = CameraMode.PHOTO
    var flashMode: FlashMode = FlashMode.OFF
    var videoQuality: VideoQuality = VideoQuality.Q720P
    var guideMode: GuideMode = GuideMode.RULE_OF_THIRDS
    var zoomSpeed: ZoomSpeed = ZoomSpeed.MS_340
    var whiteBalance: WhiteBalancePreset = WhiteBalancePreset.AUTO

    var cameraFacing: Int = Camera.CameraInfo.CAMERA_FACING_BACK
    var deviceOrientation: DeviceOrientation = DeviceOrientation.PORTRAIT
    var isRatio16x9: Boolean = true
    var timerSeconds: Int = 0
    var isHdrEnabled: Boolean = false
    var eisMode: EisMode = EisMode.STANDARD
    var isMonoFilter: Boolean = false
    var isAutoCompressEnabled: Boolean = true

    var previewWidth: Int = 1280
    var previewHeight: Int = 720
    var isTakingPicture: Boolean = false
    var isRecordingVideo: Boolean = false

    fun toggleFacing() {
        cameraFacing = if (cameraFacing == Camera.CameraInfo.CAMERA_FACING_BACK) {
            Camera.CameraInfo.CAMERA_FACING_FRONT
        } else {
            Camera.CameraInfo.CAMERA_FACING_BACK
        }
    }
}
