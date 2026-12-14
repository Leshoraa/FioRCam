/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.controller

import android.app.Activity
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import android.hardware.Camera
import com.leshoraa.fiorcam.model.CameraEngine
import com.leshoraa.fiorcam.model.CameraMode
import com.leshoraa.fiorcam.model.CameraState
import com.leshoraa.fiorcam.model.DeviceOrientation
import com.leshoraa.fiorcam.model.EisMode
import com.leshoraa.fiorcam.model.FlashMode
import com.leshoraa.fiorcam.model.GpuCameraPipeline
import com.leshoraa.fiorcam.model.GuideMode
import com.leshoraa.fiorcam.model.GyroStabilizer
import com.leshoraa.fiorcam.model.MediaRepository
import com.leshoraa.fiorcam.model.VideoAutoCompressor
import com.leshoraa.fiorcam.model.VideoQuality
import com.leshoraa.fiorcam.model.ZoomSpeed
import com.leshoraa.fiorcam.view.CameraViewHolder
import kotlin.math.abs
import kotlin.math.ceil

/**
 * CameraController - Coordinates camera models, GPU pipeline, and UI view.
 * @activity:       Host Activity for main-thread dispatch, window flags, and intents.
 * @state:          Mutable CameraState shared across the session.
 * @engine:         Camera1 hardware wrapper.
 * @mediaRepo:      DCIM/FioRCam persistence and thumbnail repository.
 * @views:          CameraViewHolder owning all view bindings and animations.
 * @hasPermissions: Predicate returning true when runtime permissions are granted.
 */
class CameraController(
    private val activity: Activity,
    private val state: CameraState,
    private val engine: CameraEngine,
    private val mediaRepo: MediaRepository,
    private val views: CameraViewHolder,
    private val hasPermissions: () -> Boolean
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gyroStabilizer = GyroStabilizer(activity.applicationContext)
    private var gpuPipeline: GpuCameraPipeline? = null
    private var isSurfaceReady = false
    private var countdownTimer: CountDownTimer? = null
    private var recStartMs = 0L

    private var dragStartY = 0f
    private var dragStartEvRatio = 0.5f
    private var isDraggingEv = false
    private var hadMultiTouchInGesture = false

    val zoomController = ZoomController(
        context = activity,
        state = state,
        views = views,
        onZoomChanged = { factor -> gpuPipeline?.zoomFactor = factor }
    )

    val isModeSwipeBlocked: Boolean
        get() = zoomController.isPinching || isDraggingEv || state.isRecordingVideo

    private val recTickRunnable = object : Runnable {
        override fun run() {
            if (!state.isRecordingVideo) return
            val elapsedSec = ((System.currentTimeMillis() - recStartMs) / 1000L).coerceAtLeast(0L)
            views.renderRecordingElapsed(elapsedSec)
            mainHandler.postDelayed(this, 500L)
        }
    }

    fun initialize() {
        views.renderHdrEis(state.isHdrEnabled, state.eisMode, state.mode == CameraMode.VIDEO)
        views.renderRatio(state.isRatio16x9, state.deviceOrientation)
        views.renderThumbnail(mediaRepo.loadLatestThumbnail())
        bindListeners()
        zoomController.bindCapsuleGesture()

        gyroStabilizer.setOrientationListener { orientation ->
            activity.runOnUiThread {
                if (state.isRecordingVideo) return@runOnUiThread
                state.deviceOrientation = orientation
                views.renderOrientation(orientation, animated = true)
                views.renderRatio(state.isRatio16x9, orientation)
                if (isGyroHorizonEffective()) {
                    gyroStabilizer.lockHorizonForOrientation(orientation)
                }
                engine.applyParameters(state)
            }
        }

        gpuPipeline = GpuCameraPipeline {
            activity.runOnUiThread {
                isSurfaceReady = true
                if (hasPermissions() && !engine.isOpen) openCamera()
            }
        }.apply {
            gyroStabilizer = this@CameraController.gyroStabilizer
        }
    }

    fun onPermissionsGranted() {
        if (hasPermissions() && isSurfaceReady && !engine.isOpen) {
            openCamera()
        }
    }

    fun onSurfaceAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        gpuPipeline?.attachDisplay(surface, width, height)
    }

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        gpuPipeline?.updateDisplaySize(width, height)
    }

    fun onSurfaceDestroyed() {
        isSurfaceReady = false
        releaseCamera()
        gpuPipeline?.detachDisplay()
    }

    fun onResume() {
        syncGyroState()
        gpuPipeline?.resumeRendering()
        if (isSurfaceReady && hasPermissions() && !engine.isOpen) {
            openCamera()
        }
    }

    fun onPause() {
        cancelCountdown()
        zoomController.cancelAnimations()
        if (state.isRecordingVideo) stopVideoRecording()
        gyroStabilizer.stop()
        gpuPipeline?.pauseRendering()
        releaseCamera()
    }

    fun onDestroy() {
        cancelCountdown()
        zoomController.cancelAnimations()
        gyroStabilizer.stop()
        gpuPipeline?.release()
        gpuPipeline = null
    }

    fun stepMode(delta: Int) {
        val modes = CameraMode.values()
        val nextIdx = (state.mode.ordinal + delta).coerceIn(0, modes.lastIndex)
        if (nextIdx != state.mode.ordinal) {
            switchMode(modes[nextIdx])
        }
    }

    private fun bindListeners() {
        views.btnFlash.setOnClickListener {
            views.toggleHeaderPopup(
                id = "flash",
                anchor = views.btnFlash,
                options = listOf(
                    CameraViewHolder.PopupOption("OFF", state.flashMode == FlashMode.OFF) {
                        setFlashMode(FlashMode.OFF)
                    },
                    CameraViewHolder.PopupOption("AUTO", state.flashMode == FlashMode.AUTO) {
                        setFlashMode(FlashMode.AUTO)
                    },
                    CameraViewHolder.PopupOption("ON", state.flashMode == FlashMode.ON) {
                        setFlashMode(FlashMode.ON)
                    }
                )
            )
        }

        views.btnRatio.setOnClickListener {
            if (state.isRecordingVideo) return@setOnClickListener
            val isLand = state.deviceOrientation.isLandscape
            views.toggleHeaderPopup(
                id = "ratio",
                anchor = views.btnRatio,
                options = listOf(
                    CameraViewHolder.PopupOption(if (isLand) "4:3" else "3:4", !state.isRatio16x9) {
                        setRatio16x9(false)
                    },
                    CameraViewHolder.PopupOption(if (isLand) "16:9" else "9:16", state.isRatio16x9) {
                        setRatio16x9(true)
                    }
                )
            )
        }

        views.btnHdr.setOnClickListener {
            if (state.isRecordingVideo) return@setOnClickListener
            views.toggleHeaderPopup(
                id = "hdr",
                anchor = views.btnHdr,
                options = listOf(
                    CameraViewHolder.PopupOption("HDR OFF", !state.isHdrEnabled) {
                        setHdrEnabled(false)
                    },
                    CameraViewHolder.PopupOption("HDR ON", state.isHdrEnabled) {
                        setHdrEnabled(true)
                    }
                )
            )
        }

        views.btnEis.setOnClickListener {
            if (state.isRecordingVideo) return@setOnClickListener
            if (state.mode != CameraMode.VIDEO) {
                Toast.makeText(activity, "EIS & GYRO hanya aktif di mode VIDEO", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            views.toggleHeaderPopup(
                id = "eis",
                anchor = views.btnEis,
                options = EisMode.values().map { mode ->
                    CameraViewHolder.PopupOption(mode.label, state.eisMode == mode) {
                        setEisMode(mode)
                    }
                }
            )
        }

        views.btnTimerWrap.setOnClickListener {
            if (state.isRecordingVideo) return@setOnClickListener
            views.toggleHeaderPopup(
                id = "timer",
                anchor = views.btnTimerWrap,
                options = listOf(
                    CameraViewHolder.PopupOption("OFF", state.timerSeconds == 0) { setTimerSeconds(0) },
                    CameraViewHolder.PopupOption("3s", state.timerSeconds == 3) { setTimerSeconds(3) },
                    CameraViewHolder.PopupOption("5s", state.timerSeconds == 5) { setTimerSeconds(5) },
                    CameraViewHolder.PopupOption("10s", state.timerSeconds == 10) { setTimerSeconds(10) }
                )
            )
        }

        views.btnQuality.setOnClickListener {
            if (state.isRecordingVideo) return@setOnClickListener
            views.toggleHeaderPopup(
                id = "quality",
                anchor = views.btnQuality,
                options = VideoQuality.values().map { q ->
                    CameraViewHolder.PopupOption(q.label, state.videoQuality == q) {
                        setVideoQuality(q)
                    }
                }
            )
        }

        views.btnSettings.setOnClickListener {
            views.toggleSettingsPopup(
                anchor = views.btnSettings,
                rows = listOf(
                    CameraViewHolder.SettingsRow(
                        title = "Guide",
                        value = "${state.guideMode.label} ›",
                        isActive = state.guideMode != GuideMode.OFF,
                        keepOpenOnSelect = true
                    ) {
                        openGuidePickerPopup()
                    },
                    CameraViewHolder.SettingsRow(
                        title = "Zoom Speed",
                        value = "${state.zoomSpeed.label} ›",
                        isActive = true,
                        keepOpenOnSelect = true
                    ) {
                        openZoomSpeedPickerPopup()
                    },
                    CameraViewHolder.SettingsRow(
                        title = "B&W Filter",
                        value = if (state.isMonoFilter) "ON" else "OFF",
                        isActive = state.isMonoFilter
                    ) {
                        toggleMonoFilter()
                    },
                    CameraViewHolder.SettingsRow(
                        title = "Auto Compress",
                        value = if (state.isAutoCompressEnabled) "ON" else "OFF",
                        isActive = state.isAutoCompressEnabled
                    ) {
                        state.isAutoCompressEnabled = !state.isAutoCompressEnabled
                    }
                )
            )
        }

        views.modeVideo.setOnClickListener { switchMode(CameraMode.VIDEO) }
        views.modePhoto.setOnClickListener { switchMode(CameraMode.PHOTO) }
        views.modePro.setOnClickListener { switchMode(CameraMode.PRO) }

        views.btnProEv.setOnClickListener {
            val nextRatio = when {
                views.overlayView.exposureRatio < 0.35f -> 0.5f
                views.overlayView.exposureRatio < 0.65f -> 0.8f
                else -> 0.2f
            }
            setExposureByRatio(nextRatio)
        }

        views.btnProWb.setOnClickListener {
            state.whiteBalance = state.whiteBalance.next()
            views.renderProWb(state.whiteBalance.label)
            engine.applyParameters(state)
        }

        views.btnProMono.setOnClickListener { toggleMonoFilter() }

        views.btnShutter.setOnClickListener { onShutterTapped() }

        views.btnFlip.setOnClickListener {
            views.animateFlipButton()
            state.toggleFacing()
            zoomController.reset(animated = false)
            restartCamera()
        }

        views.btnGallery.setOnClickListener { openGallery() }

        views.overlayView.setOnTouchListener { _, event -> handleViewfinderTouch(event) }
    }

    private fun handleViewfinderTouch(event: MotionEvent): Boolean {
        zoomController.onPinchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            hadMultiTouchInGesture = false
        }
        /*
         * Ignore the trailing single-finger ACTION_UP after a 2-finger pinch
         * so releasing a pinch never triggers AE metering / brightness spikes.
         */
        if (zoomController.isPinching || event.pointerCount > 1) {
            hadMultiTouchInGesture = true
            return true
        }
        if (hadMultiTouchInGesture) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                hadMultiTouchInGesture = false
            }
            return true
        }
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartY = event.y
                dragStartEvRatio = views.overlayView.exposureRatio
                isDraggingEv = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = dragStartY - event.y
                if (views.overlayView.isFocusVisible() && abs(dy) > 18f) {
                    isDraggingEv = true
                    val deltaRatio = dy / (views.overlayView.height * 0.45f)
                    setExposureByRatio((dragStartEvRatio + deltaRatio).coerceIn(0f, 1f))
                    views.overlayView.keepFocusAlive()
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                if (views.isPopupOpen) {
                    views.dismissHeaderPopup()
                } else if (!isDraggingEv) {
                    views.overlayView.showFocusAt(event.x, event.y)
                    engine.triggerTapFocus(
                        event.x,
                        event.y,
                        views.overlayView.width,
                        views.overlayView.height
                    )
                }
                true
            }
            else -> false
        }
    }

    private fun openGuidePickerPopup() {
        views.toggleHeaderPopup(
            id = "guides",
            anchor = views.btnSettings,
            options = GuideMode.values().map { mode ->
                CameraViewHolder.PopupOption(mode.label, state.guideMode == mode) {
                    state.guideMode = mode
                    views.renderGuide(mode)
                }
            }
        )
    }

    private fun openZoomSpeedPickerPopup() {
        views.toggleHeaderPopup(
            id = "zoom_speed",
            anchor = views.btnSettings,
            maxPerRow = 5,
            options = ZoomSpeed.values().map { speed ->
                CameraViewHolder.PopupOption(speed.label, state.zoomSpeed == speed) {
                    state.zoomSpeed = speed
                }
            }
        )
    }

    private fun setFlashMode(mode: FlashMode) {
        state.flashMode = mode
        views.renderFlash(mode)
        engine.applyParameters(state)
    }

    private fun setRatio16x9(enabled: Boolean) {
        if (state.isRatio16x9 == enabled) return
        state.isRatio16x9 = enabled
        views.renderRatio(enabled, state.deviceOrientation)
        restartCamera()
    }

    private fun isGyroHorizonEffective(): Boolean =
        state.mode == CameraMode.VIDEO && state.eisMode == EisMode.GYRO

    private fun syncGyroState() {
        val effectiveMode = if (state.mode == CameraMode.VIDEO) state.eisMode else EisMode.OFF
        gyroStabilizer.start(effectiveMode)
        if (effectiveMode == EisMode.GYRO) {
            gyroStabilizer.lockHorizonForOrientation(state.deviceOrientation)
        }
        gpuPipeline?.activeEisMode = effectiveMode
    }

    private fun setHdrEnabled(enabled: Boolean) {
        state.isHdrEnabled = enabled
        views.renderHdrEis(state.isHdrEnabled, state.eisMode, state.mode == CameraMode.VIDEO)
        engine.applyParameters(state)
    }

    private fun setEisMode(mode: EisMode) {
        if (mode == EisMode.GYRO && !gyroStabilizer.hasHardwareGyro) {
            Toast.makeText(activity, "Sensor gyro tidak tersedia", Toast.LENGTH_SHORT).show()
            return
        }
        state.eisMode = mode
        views.renderHdrEis(state.isHdrEnabled, state.eisMode, state.mode == CameraMode.VIDEO)
        syncGyroState()
        engine.applyParameters(state)
    }

    private fun setTimerSeconds(seconds: Int) {
        state.timerSeconds = seconds
        views.renderTimerBadge(seconds)
    }

    private fun setVideoQuality(quality: VideoQuality) {
        if (state.videoQuality == quality) return
        state.videoQuality = quality
        views.renderQuality(quality.label)
        if (state.mode == CameraMode.VIDEO) restartCamera()
    }

    private fun toggleMonoFilter() {
        state.isMonoFilter = !state.isMonoFilter
        views.renderProMono(state.isMonoFilter)
        engine.applyParameters(state)
    }

    private fun switchMode(mode: CameraMode) {
        if (state.isRecordingVideo || state.mode == mode) return
        val wasVideo = (state.mode == CameraMode.VIDEO)
        state.mode = mode
        views.modeRow.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        views.renderMode(mode, state.isRecordingVideo, animated = true)
        views.renderHdrEis(state.isHdrEnabled, state.eisMode, state.mode == CameraMode.VIDEO)
        syncGyroState()
        /* Avoid camera restart when 720p preview already matches video resolution. */
        if (state.videoQuality != VideoQuality.Q720P && (wasVideo != (mode == CameraMode.VIDEO))) {
            restartCamera()
        } else if (wasVideo != (mode == CameraMode.VIDEO)) {
            engine.applyParameters(state)
        }
    }

    private fun setExposureByRatio(ratio: Float) {
        views.overlayView.exposureRatio = ratio
        val ev = engine.setExposureRatio(ratio)
        if (ev != null) {
            views.renderProEv(ev)
        }
    }

    private fun onShutterTapped() {
        views.animateShutterPress()
        if (countdownTimer != null) {
            cancelCountdown()
            return
        }
        if (state.mode == CameraMode.VIDEO) {
            if (state.isRecordingVideo) {
                stopVideoRecording()
            } else if (state.timerSeconds > 0) {
                startCountdown { startVideoRecording() }
            } else {
                startVideoRecording()
            }
        } else {
            if (state.timerSeconds > 0) {
                startCountdown { capturePhoto() }
            } else {
                capturePhoto()
            }
        }
    }

    private fun startCountdown(onComplete: () -> Unit) {
        cancelCountdown()
        var lastShownSec = -1
        countdownTimer = object : CountDownTimer(state.timerSeconds * 1000L, 100L) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = ceil(millisUntilFinished / 1000.0).toInt().coerceAtLeast(1)
                if (sec != lastShownSec) {
                    lastShownSec = sec
                    views.showCountdownTick(sec)
                }
            }

            override fun onFinish() {
                countdownTimer = null
                views.hideCountdown()
                onComplete()
            }
        }.start()
    }

    private fun cancelCountdown() {
        countdownTimer?.cancel()
        countdownTimer = null
        views.hideCountdown()
    }

    private fun capturePhoto() {
        if (!engine.isOpen || state.isTakingPicture) return
        state.isTakingPicture = true
        views.animateShutterFlash()

        val activeZoom = zoomController.currentZoom
        engine.takePicture(
            onJpeg = { data ->
                try {
                    val saved = mediaRepo.savePhoto(data, activeZoom)
                    views.renderThumbnail(saved.thumbnail)
                } catch (_: Exception) {
                    Toast.makeText(activity, "Gagal simpan foto", Toast.LENGTH_SHORT).show()
                }
                state.isTakingPicture = false
            },
            onError = {
                state.isTakingPicture = false
            }
        )
    }

    private fun startVideoRecording() {
        val pipeline = gpuPipeline ?: return
        val outFile = mediaRepo.createOutputFile("VID", "mp4")
        val orient = state.deviceOrientation
        val outW = if (orient.isLandscape) state.previewWidth else state.previewHeight
        val outH = if (orient.isLandscape) state.previewHeight else state.previewWidth
        val targetFps = if (state.videoQuality == VideoQuality.Q1080P) 30 else 60

        if (isGyroHorizonEffective()) {
            gyroStabilizer.lockHorizonForOrientation(orient)
        }

        if (!pipeline.startRecording(outFile, outW, outH, targetFps, orient)) {
            Toast.makeText(
                activity,
                "Gagal memulai rekaman: ${pipeline.lastError}",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        state.isRecordingVideo = true
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        recStartMs = System.currentTimeMillis()
        views.renderRecordingElapsed(0L)
        views.animateRecordingChrome(true)
        mainHandler.post(recTickRunnable)
        views.renderShutter(state.mode, isRecording = true)
        if (state.flashMode == FlashMode.ON) engine.applyParameters(state)
    }

    private fun stopVideoRecording() {
        val pipeline = gpuPipeline ?: return
        if (!state.isRecordingVideo) return
        state.isRecordingVideo = false
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainHandler.removeCallbacks(recTickRunnable)
        views.animateRecordingChrome(false)
        views.renderShutter(state.mode, isRecording = false)
        views.shiftHeaderForSaveProgress(true, state.videoQuality)
        views.saveProgressView.startSaving()

        val shouldCompress = state.isAutoCompressEnabled
        val quality = state.videoQuality
        Thread {
            val saved = pipeline.stopRecording()
            if (saved == null) {
                activity.runOnUiThread {
                    views.saveProgressView.hideImmediate()
                    views.shiftHeaderForSaveProgress(false, quality)
                    Toast.makeText(
                        activity,
                        "Gagal menyimpan video: ${pipeline.lastError}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@Thread
            }

            activity.runOnUiThread {
                views.saveProgressView.updateProgress(0.24f)
                views.renderThumbnail(mediaRepo.registerVideo(saved))
            }

            val result = if (shouldCompress) {
                VideoAutoCompressor.compressInPlace(saved) { frac ->
                    activity.runOnUiThread {
                        views.saveProgressView.updateProgress(0.24f + frac * 0.72f)
                    }
                }
            } else {
                VideoAutoCompressor.Result(saved, saved.length(), saved.length(), false)
            }

            mediaRepo.finalizeVideo(result.file)
            activity.runOnUiThread {
                views.saveProgressView.completeAndDismiss {
                    views.shiftHeaderForSaveProgress(false, quality)
                }
            }
        }.start()
    }

    private fun openCamera() {
        val surface = gpuPipeline?.cameraSurfaceTexture ?: return
        try {
            val result = engine.open(state, surface)
            state.previewWidth = result.previewWidth
            state.previewHeight = result.previewHeight
            gpuPipeline?.sourceAspectPortrait =
                result.previewHeight.toFloat() / result.previewWidth.coerceAtLeast(1).toFloat()
            gpuPipeline?.isFrontCamera =
                (state.cameraFacing == Camera.CameraInfo.CAMERA_FACING_FRONT)
            views.adjustPreviewAspectRatio(result.previewWidth, result.previewHeight, state.isRatio16x9)
            zoomController.reset(animated = false)
        } catch (e: Exception) {
            Toast.makeText(activity, "Kamera tidak tersedia: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun releaseCamera() {
        zoomController.cancelAnimations()
        engine.release()
    }

    private fun restartCamera() {
        releaseCamera()
        if (isSurfaceReady && hasPermissions()) openCamera()
    }

    private fun openGallery() {
        try {
            val target = mediaRepo.resolveLatestMediaTarget()
            val intent = if (target != null) {
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(target.first, target.second)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_VIEW).apply {
                    type = "image/*"
                }
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(activity, "Buka Gallery untuk melihat hasil", Toast.LENGTH_SHORT).show()
        }
    }
}
