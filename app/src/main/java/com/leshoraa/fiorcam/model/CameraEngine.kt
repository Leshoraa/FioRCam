/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
@file:Suppress("DEPRECATION")

package com.leshoraa.fiorcam.model

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Camera
import kotlin.math.abs

/**
 * CameraEngine - Encapsulates Camera1 hardware lifecycle and parameter control.
 *
 * Tuned for MT6795 (Helio X10) ISP constraints: caps preview height at 1080 to
 * keep OMX.MTK.VIDEO.ENCODER.AVC within its 1920x1080 limit and selects the
 * widest variable FPS range up to 30 fps so low-light exposure stays bright.
 */
class CameraEngine {

    data class OpenResult(
        val previewWidth: Int,
        val previewHeight: Int
    )

    private var camera: Camera? = null

    val isOpen: Boolean
        get() = camera != null

    /**
     * open() - Acquire Camera1 device, configure sizes/FPS, and start preview.
     * @state:   Current camera session settings.
     * @surface: OES SurfaceTexture owned by GpuCameraPipeline.
     *
     * Return: Selected preview dimensions on success, or throws on HAL failure.
     */
    fun open(state: CameraState, surface: SurfaceTexture): OpenResult {
        val camId = findCameraId(state.cameraFacing)
        val cam = Camera.open(camId)
        camera = cam
        cam.setDisplayOrientation(90)

        val params = cam.parameters
        params.previewFormat = ImageFormat.NV21

        val targetRatio = if (state.isRatio16x9) 16f / 9f else 4f / 3f
        val maxW = if (state.mode == CameraMode.VIDEO) state.videoQuality.maxWidth else 1280
        val bestPreview = pickBestPreviewSize(params.supportedPreviewSizes, targetRatio, maxW)
        params.setPreviewSize(bestPreview.width, bestPreview.height)

        val bestPicture = pickBestPictureSize(params.supportedPictureSizes, targetRatio)
        params.setPictureSize(bestPicture.width, bestPicture.height)
        params.jpegQuality = 95
        params.setRotation(computeJpegRotation(state))

        params.setRecordingHint(state.mode == CameraMode.VIDEO)
        configurePreviewFpsRange(params)
        configureFocusMode(params)

        cam.parameters = params
        applyParameters(state)

        cam.setPreviewTexture(surface)
        cam.startPreview()

        return OpenResult(bestPreview.width, bestPreview.height)
    }

    /**
     * applyParameters() - Push mutable session flags to the active camera HAL.
     * @state: Current session configuration (flash, HDR, EIS, WB, mono effect).
     */
    fun applyParameters(state: CameraState) {
        val cam = camera ?: return
        try {
            val p = cam.parameters
            val desiredFlash = when {
                state.mode == CameraMode.VIDEO && state.flashMode == FlashMode.ON ->
                    Camera.Parameters.FLASH_MODE_TORCH
                state.flashMode == FlashMode.ON -> Camera.Parameters.FLASH_MODE_ON
                state.flashMode == FlashMode.AUTO -> Camera.Parameters.FLASH_MODE_AUTO
                else -> Camera.Parameters.FLASH_MODE_OFF
            }
            if (p.supportedFlashModes?.contains(desiredFlash) == true) {
                p.flashMode = desiredFlash
            }

            val desiredScene = if (state.isHdrEnabled) {
                Camera.Parameters.SCENE_MODE_HDR
            } else {
                Camera.Parameters.SCENE_MODE_AUTO
            }
            if (p.supportedSceneModes?.contains(desiredScene) == true) {
                p.sceneMode = desiredScene
            }

            /*
             * Enable MTK hardware EIS only in VIDEO + STANDARD mode. PHOTO/PRO
             * stay uncropped for 1:1 framing guides, and GYRO mode uses our
             * OpenGL 200 Hz gyro stabilizer without double-cropping.
             */
            if (p.isVideoStabilizationSupported) {
                p.videoStabilization =
                    (state.mode == CameraMode.VIDEO && state.eisMode == EisMode.STANDARD)
            }
            p.setRotation(computeJpegRotation(state))

            val wb = state.whiteBalance.cameraValue
            if (p.supportedWhiteBalance?.contains(wb) == true) {
                p.whiteBalance = wb
            }

            val effect = if (state.isMonoFilter) {
                Camera.Parameters.EFFECT_MONO
            } else {
                Camera.Parameters.EFFECT_NONE
            }
            if (p.supportedColorEffects?.contains(effect) == true) {
                p.colorEffect = effect
            }
            cam.parameters = p
        } catch (_: Exception) {
            /* Ignore transient HAL parameter rejections during mode changes. */
        }
    }

    /**
     * setExposureRatio() - Map normalized [0, 1] slider ratio to EV steps.
     * @ratio: Normalized exposure slider value (0.5 = neutral 0 EV).
     *
     * Return: Applied EV step integer, or null if unsupported/unavailable.
     */
    fun setExposureRatio(ratio: Float): Int? {
        val cam = camera ?: return null
        return try {
            val p = cam.parameters
            val minEv = p.minExposureCompensation
            val maxEv = p.maxExposureCompensation
            if (maxEv <= minEv) return null
            val ev = (minEv + ((maxEv - minEv) * ratio).toInt()).coerceIn(minEv, maxEv)
            p.exposureCompensation = ev
            cam.parameters = p
            ev
        } catch (_: Exception) {
            null
        }
    }

    /**
     * triggerTapFocus() - Set AF/AE metering region around a normalized tap.
     * @x:          Touch X in overlay coordinates.
     * @y:          Touch Y in overlay coordinates.
     * @viewWidth:  Overlay width in pixels.
     * @viewHeight: Overlay height in pixels.
     */
    fun triggerTapFocus(x: Float, y: Float, viewWidth: Int, viewHeight: Int) {
        val cam = camera ?: return
        try {
            val p = cam.parameters
            if (p.maxNumFocusAreas > 0) {
                val nx = ((x / viewWidth.coerceAtLeast(1)) * 2000f - 1000f).toInt()
                val ny = ((y / viewHeight.coerceAtLeast(1)) * 2000f - 1000f).toInt()
                val rect = Rect(
                    (nx - 120).coerceIn(-1000, 1000),
                    (ny - 120).coerceIn(-1000, 1000),
                    (nx + 120).coerceIn(-1000, 1000),
                    (ny + 120).coerceIn(-1000, 1000)
                )
                p.focusAreas = listOf(Camera.Area(rect, 1000))
                if (p.maxNumMeteringAreas > 0) {
                    p.meteringAreas = listOf(Camera.Area(rect, 1000))
                }
                cam.parameters = p
            }
            cam.cancelAutoFocus()
            cam.autoFocus { _, _ -> }
        } catch (_: Exception) {
            /* Some front sensors do not support AF/AE regions. */
        }
    }

    /**
     * takePicture() - Capture a full-resolution JPEG and resume preview.
     * @onJpeg:  Callback receiving raw JPEG bytes.
     * @onError: Callback invoked if capture fails before callback delivery.
     */
    fun takePicture(onJpeg: (ByteArray) -> Unit, onError: () -> Unit) {
        val cam = camera ?: run {
            onError()
            return
        }
        try {
            cam.takePicture(null, null) { data, activeCam ->
                onJpeg(data)
                try {
                    activeCam.startPreview()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
            onError()
        }
    }

    fun release() {
        try {
            camera?.setPreviewCallbackWithBuffer(null)
            camera?.stopPreview()
            camera?.release()
        } catch (_: Exception) {
        }
        camera = null
    }

    private fun computeJpegRotation(state: CameraState): Int {
        val isFront = state.cameraFacing == Camera.CameraInfo.CAMERA_FACING_FRONT
        return when (state.deviceOrientation) {
            DeviceOrientation.PORTRAIT -> if (isFront) 270 else 90
            DeviceOrientation.LANDSCAPE_LEFT -> if (isFront) 180 else 0
            DeviceOrientation.LANDSCAPE_RIGHT -> if (isFront) 0 else 180
        }
    }

    private fun configurePreviewFpsRange(params: Camera.Parameters) {
        val fpsRanges = params.supportedPreviewFpsRange
        if (fpsRanges.isNullOrEmpty()) return
        /*
         * Select lowest min FPS with max >= 30000 (e.g. 5000..30000 on MT6795)
         * so indoor scenes retain longer exposure while bright scenes hit 30fps.
         */
        val bestFps = fpsRanges
            .filter { it[Camera.Parameters.PREVIEW_FPS_MAX_INDEX] >= 30000 }
            .minByOrNull { it[Camera.Parameters.PREVIEW_FPS_MIN_INDEX] }
            ?: fpsRanges.maxByOrNull { it[Camera.Parameters.PREVIEW_FPS_MAX_INDEX] }
        if (bestFps != null) {
            params.setPreviewFpsRange(
                bestFps[Camera.Parameters.PREVIEW_FPS_MIN_INDEX],
                bestFps[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]
            )
        }
    }

    private fun configureFocusMode(params: Camera.Parameters) {
        val supported = params.supportedFocusModes ?: return
        when {
            supported.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO) ->
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
            supported.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) ->
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
        }
    }

    private fun findCameraId(facing: Int): Int {
        val info = Camera.CameraInfo()
        for (i in 0 until Camera.getNumberOfCameras()) {
            Camera.getCameraInfo(i, info)
            if (info.facing == facing) return i
        }
        return 0
    }

    private fun pickBestPreviewSize(
        sizes: List<Camera.Size>,
        targetRatio: Float,
        maxW: Int
    ): Camera.Size {
        val ratioMatched = sizes.filter {
            abs((it.width.toFloat() / it.height) - targetRatio) < 0.08f &&
                it.width <= maxW && it.height <= 1080
        }
        if (ratioMatched.isNotEmpty()) {
            return ratioMatched.maxByOrNull { it.width * it.height }!!
        }
        val anyRatioMatched = sizes.filter {
            abs((it.width.toFloat() / it.height) - targetRatio) < 0.08f && it.height <= 1080
        }
        if (anyRatioMatched.isNotEmpty()) {
            return anyRatioMatched.minByOrNull { abs(it.width - maxW) }!!
        }
        return sizes.minByOrNull { abs(it.width - maxW) } ?: sizes.first()
    }

    private fun pickBestPictureSize(sizes: List<Camera.Size>, targetRatio: Float): Camera.Size {
        val matching = sizes.filter { abs((it.width.toFloat() / it.height) - targetRatio) < 0.12f }
        val pool = if (matching.isNotEmpty()) matching else sizes
        return pool.maxByOrNull { it.width * it.height } ?: sizes.first()
    }
}
