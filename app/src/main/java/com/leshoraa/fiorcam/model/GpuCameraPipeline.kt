/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.model

import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * GpuCameraPipeline - Zero-copy OpenGL ES 2.0 preview and Surface recorder.
 * @onCameraTextureReady: Callback invoked on the GL thread when the OES
 *                        SurfaceTexture is ready for Camera.setPreviewTexture().
 *
 * Streams Camera1 frames via an OES GPU texture to both the 60 fps TextureView
 * preview and OMX.MTK.VIDEO.ENCODER.AVC createInputSurface() with monotonic
 * timestamps, zero B-frames, and uninterrupted mid-recording camera flips.
 */
class GpuCameraPipeline(
    private val onCameraTextureReady: (SurfaceTexture) -> Unit
) {
    private val tag = "FioRCamGL"

    private val glThread = HandlerThread(
        "FioRCam-GL",
        Process.THREAD_PRIORITY_URGENT_DISPLAY
    ).apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var displaySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var displayWidth = 1080
    private var displayHeight = 1920

    private var programId = 0
    private var aPosLoc = 0
    private var aTexLoc = 0
    private var uTexMatrixLoc = 0
    private var uZoomLoc = 0
    private var uRollRadLoc = 0
    private var uSrcAspectLoc = 0
    private var uOutAspectLoc = 0
    private var uShakeOffsetLoc = 0

    private var oesTexId = 0

    @Volatile
    var cameraSurfaceTexture: SurfaceTexture? = null
        private set

    private val frameAvailable = AtomicBoolean(false)
    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    @Volatile
    var zoomFactor: Float = 1.0f

    @Volatile
    var activeEisMode: EisMode = EisMode.OFF

    @Volatile
    var isFrontCamera: Boolean = false

    @Volatile
    var sourceAspectPortrait: Float = 9f / 16f

    @Volatile
    var gyroStabilizer: GyroStabilizer? = null

    @Volatile
    private var lastDisplayedZoom: Float = -1f
    private var lastDisplayedRoll: Float = 0f
    private val forceRedraw = AtomicBoolean(true)
    private var isDisplayAttached = false

    private var recBaseRollRad: Float = 0f
    private var recUnitScale: Float = 1.0f

    private val isRecording = AtomicBoolean(false)
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderInputSurface: Surface? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var audioThread: Thread? = null

    private var encWidth = 720
    private var encHeight = 1280
    private var encTargetFps = 60
    private var lastEncodedZoom = 1.0f
    private var recStartNs = 0L
    private var lastRecPtsNs = -1L

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private val muxerLock = Any()
    private var lastMuxedVideoPtsUs = -1L
    private var lastMuxedAudioPtsUs = -1L
    private var totalAudioSamples = 0L
    private var videoSamplesWritten = 0
    private var currentOutputFile: File? = null

    var lastError: String = ""
        private set

    private val released = AtomicBoolean(false)
    private val renderBusy = AtomicBoolean(false)
    private var vsyncActive = false

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

    private val quadTexCoords: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    private val vsyncCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!vsyncActive || released.get()) return
            /*
             * Render only when a new camera frame arrives or zoom is actively
             * changing. Skipping idle VSYNC ticks cuts GPU and SurfaceFlinger
             * power in half while preserving full 60 fps zoom transitions.
             */
            val needsRender = frameAvailable.get() ||
                activeEisMode != EisMode.OFF ||
                abs(zoomFactor - lastDisplayedZoom) > 0.001f ||
                forceRedraw.get()
            if (needsRender && renderBusy.compareAndSet(false, true)) {
                glHandler.post {
                    try {
                        renderFrame()
                    } finally {
                        renderBusy.set(false)
                    }
                }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun attachDisplay(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        isDisplayAttached = true
        forceRedraw.set(true)
        glHandler.post {
            if (released.get()) return@post
            displayWidth = width.coerceAtLeast(1)
            displayHeight = height.coerceAtLeast(1)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                initEgl()
            }
            if (displaySurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, displaySurface)
                displaySurface = EGL14.EGL_NO_SURFACE
            }
            val attribs = intArrayOf(EGL14.EGL_NONE)
            displaySurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                eglConfig,
                surfaceTexture,
                attribs,
                0
            )
            /* Make EGL context current before compiling shaders or OES textures. */
            EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            if (programId == 0) {
                initGlResources()
            }

            if (cameraSurfaceTexture == null) {
                val st = SurfaceTexture(oesTexId).apply {
                    setOnFrameAvailableListener { frameAvailable.set(true) }
                }
                cameraSurfaceTexture = st
                onCameraTextureReady(st)
            } else {
                onCameraTextureReady(cameraSurfaceTexture!!)
            }
        }
        startVsyncLoop()
    }

    fun updateDisplaySize(width: Int, height: Int) {
        forceRedraw.set(true)
        glHandler.post {
            displayWidth = width.coerceAtLeast(1)
            displayHeight = height.coerceAtLeast(1)
        }
    }

    /**
     * pauseRendering() - Stop the Choreographer VSYNC loop when backgrounded.
     *
     * Android keeps TextureView surfaces alive across screen-off and Home
     * transitions; stopping VSYNC here prevents continuous background GPU wakeups.
     */
    fun pauseRendering() {
        stopVsyncLoop()
        frameAvailable.set(false)
    }

    fun resumeRendering() {
        if (isDisplayAttached && !released.get()) {
            forceRedraw.set(true)
            startVsyncLoop()
        }
    }

    fun detachDisplay() {
        isDisplayAttached = false
        stopVsyncLoop()
        glHandler.post {
            if (displaySurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                EGL14.eglDestroySurface(eglDisplay, displaySurface)
                displaySurface = EGL14.EGL_NO_SURFACE
            }
        }
    }

    private fun startVsyncLoop() {
        if (vsyncActive) return
        vsyncActive = true
        Choreographer.getInstance().postFrameCallback(vsyncCallback)
    }

    private fun stopVsyncLoop() {
        vsyncActive = false
        Choreographer.getInstance().removeFrameCallback(vsyncCallback)
    }

    /**
     * startRecording() - Begin zero-copy GPU Surface encoding to an MP4 file.
     * @outputFile:  Destination MP4 file path.
     * @outW:        Encoder width in pixels (portrait or landscape, 16px aligned).
     * @outH:        Encoder height in pixels (portrait or landscape, 16px aligned).
     * @targetFps:   Encoder target frame rate (60 for <=720p, 30 for 1080p).
     * @orientation: Starting physical orientation for upright pixel encoding.
     *
     * Return: true if video/audio encoders and muxer initialized cleanly.
     */
    fun startRecording(
        outputFile: File,
        outW: Int,
        outH: Int,
        targetFps: Int,
        orientation: DeviceOrientation = DeviceOrientation.PORTRAIT
    ): Boolean {
        val latch = CountDownLatch(1)
        var startedOk = false
        glHandler.post {
            startedOk = startRecordingOnGl(outputFile, outW, outH, targetFps, orientation)
            latch.countDown()
        }
        latch.await(2000, TimeUnit.MILLISECONDS)
        return startedOk
    }

    private fun startRecordingOnGl(
        outputFile: File,
        outW: Int,
        outH: Int,
        targetFps: Int,
        orientation: DeviceOrientation
    ): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || isRecording.get()) return false
        return try {
            /* MTK hardware AVC encoder requires 16-pixel macroblock alignment. */
            encWidth = (outW / 16) * 16
            encHeight = (outH / 16) * 16
            encTargetFps = targetFps
            recBaseRollRad = when (orientation) {
                DeviceOrientation.PORTRAIT -> 0f
                DeviceOrientation.LANDSCAPE_LEFT -> (-Math.PI * 0.5).toFloat()
                DeviceOrientation.LANDSCAPE_RIGHT -> (Math.PI * 0.5).toFloat()
            }
            val encAspect = encWidth.toFloat() / encHeight.coerceAtLeast(1).toFloat()
            recUnitScale = GyroStabilizer.computeInscribedScale(
                recBaseRollRad,
                sourceAspectPortrait,
                encAspect
            )
            currentOutputFile = outputFile
            lastError = ""
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            lastMuxedVideoPtsUs = -1L
            lastMuxedAudioPtsUs = -1L
            totalAudioSamples = 0L
            videoSamplesWritten = 0

            val codec = try {
                MediaCodec.createByCodecName("OMX.MTK.VIDEO.ENCODER.AVC")
            } catch (_: Exception) {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            videoCodec = codec

            val maxDim = maxOf(encWidth, encHeight)
            val bitrate = when {
                maxDim >= 1920 -> 5_500_000
                maxDim >= 1280 -> 3_800_000
                else -> 2_000_000
            }

            val vFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                encWidth,
                encHeight
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(
                    MediaFormat.KEY_LEVEL,
                    if (maxDim >= 1920) MediaCodecInfo.CodecProfileLevel.AVCLevel4
                    else MediaCodecInfo.CodecProfileLevel.AVCLevel32
                )
            }
            codec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inSurface = codec.createInputSurface()
            encoderInputSurface = inSurface
            codec.start()

            val attribs = intArrayOf(EGL14.EGL_NONE)
            encoderSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                eglConfig,
                inSurface,
                attribs,
                0
            )

            /* Orientation hint is 0 because OES frames are rendered upright in GL. */
            muxer = MediaMuxer(
                outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            ).apply {
                setOrientationHint(0)
            }

            setupAudio()

            recStartNs = System.nanoTime()
            lastRecPtsNs = -1L
            isRecording.set(true)
            startAudioLoop()
            true
        } catch (e: Exception) {
            lastError = "${e.javaClass.simpleName}:${e.message}"
            Log.e(tag, "startRecording failed: $lastError", e)
            stopRecordingOnGl()
            false
        }
    }

    /**
     * stopRecording() - Drain encoders, finalize muxer, and return the MP4 file.
     *
     * Context: Blocking; call off the main thread.
     * Return: Validated MP4 file (> 1 KiB), or null if recording produced no frames.
     */
    fun stopRecording(): File? {
        if (!isRecording.getAndSet(false)) return null
        /* Stop AudioRecord first so its blocking read() unblocks immediately. */
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioThread?.join(2000) } catch (_: Exception) {}

        val latch = CountDownLatch(1)
        var result: File? = null
        glHandler.post {
            result = stopRecordingOnGl()
            latch.countDown()
        }
        latch.await(4000, TimeUnit.MILLISECONDS)
        return result
    }

    private fun stopRecordingOnGl(): File? {
        val vCodec = videoCodec
        val info = MediaCodec.BufferInfo()
        if (vCodec != null) {
            try {
                vCodec.signalEndOfInputStream()
                drainVideo(vCodec, info, true)
            } catch (e: Exception) {
                Log.w(tag, "EOS drain warning", e)
            }
        }

        if (encoderSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (displaySurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            }
            EGL14.eglDestroySurface(eglDisplay, encoderSurface)
            encoderSurface = EGL14.EGL_NO_SURFACE
        }
        try { encoderInputSurface?.release() } catch (_: Exception) {}
        encoderInputSurface = null

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null

        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null

        var muxOk = false
        synchronized(muxerLock) {
            try {
                if (muxerStarted && videoSamplesWritten > 0) {
                    muxer?.stop()
                    muxOk = true
                } else {
                    lastError = "no_samples(v=$videoSamplesWritten,mux=$muxerStarted)"
                }
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}:${e.message}"
                Log.e(tag, "Muxer stop failed: $lastError", e)
            }
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
            muxerStarted = false
        }

        val outFile = currentOutputFile
        currentOutputFile = null
        return if (muxOk && outFile != null && outFile.exists() && outFile.length() > 1024) {
            outFile
        } else {
            outFile?.delete()
            null
        }
    }

    private fun renderFrame() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || displaySurface == EGL14.EGL_NO_SURFACE) return
        val st = cameraSurfaceTexture ?: return

        EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
        val gotNewCameraFrame = frameAvailable.getAndSet(false)
        if (gotNewCameraFrame) {
            try {
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
            } catch (_: Exception) {
                return
            }
        }

        val userZoom = zoomFactor.coerceIn(1.0f, 6.0f)
        val srcAspect = sourceAspectPortrait.coerceAtLeast(0.2f)
        val dispAspect = displayWidth.toFloat() / displayHeight.coerceAtLeast(1).toFloat()
        val stab = gyroStabilizer
        val eisMode = activeEisMode

        val previewTransform = if (eisMode != EisMode.OFF && stab != null) {
            stab.sampleTransform(srcAspect, dispAspect, isFrontCamera)
        } else {
            GyroStabilizer.FrameTransform(0f, 1.0f, 0f, 0f)
        }

        val previewZoom = maxOf(userZoom, previewTransform.minCropScale)
        val isZoomChanging = abs(userZoom - lastDisplayedZoom) > 0.001f
        val isRollChanging = abs(previewTransform.rollRad - lastDisplayedRoll) > 0.0015f
        val isShakeActive = eisMode == EisMode.STANDARD &&
            (abs(previewTransform.shakeOffsetX) > 0.0005f || abs(previewTransform.shakeOffsetY) > 0.0005f)
        val shouldRedraw = gotNewCameraFrame || isZoomChanging || isRollChanging || isShakeActive ||
            forceRedraw.getAndSet(false)
        if (shouldRedraw) {
            lastDisplayedZoom = userZoom
            lastDisplayedRoll = previewTransform.rollRad
            GLES20.glViewport(0, 0, displayWidth, displayHeight)
            drawOesQuad(
                zoom = previewZoom,
                rollRad = previewTransform.rollRad,
                srcAspect = srcAspect,
                outAspect = dispAspect,
                shakeX = previewTransform.shakeOffsetX,
                shakeY = previewTransform.shakeOffsetY
            )
            EGL14.eglSwapBuffers(eglDisplay, displaySurface)
        }

        /*
         * Lock recording cadence to sensor frames to avoid 3:2 pulldown judder,
         * while allowing 60 fps emission during active zoom or gyro motion.
         */
        if (isRecording.get() && encoderSurface != EGL14.EGL_NO_SURFACE) {
            val isEncZoomChanging = abs(userZoom - lastEncodedZoom) > 0.002f
            val shouldEncode = gotNewCameraFrame ||
                (encTargetFps >= 50 && (isEncZoomChanging || isRollChanging))
            if (shouldEncode) {
                lastEncodedZoom = userZoom
                val nowNs = (System.nanoTime() - recStartNs).coerceAtLeast(0L)
                val ptsNs = if (nowNs <= lastRecPtsNs) lastRecPtsNs + 1_000_000L else nowNs
                lastRecPtsNs = ptsNs

                val encAspect = encWidth.toFloat() / encHeight.coerceAtLeast(1).toFloat()
                val encRoll = recBaseRollRad + previewTransform.rollRad
                val encMinCrop = when (eisMode) {
                    EisMode.GYRO ->
                        GyroStabilizer.computeInscribedScale(encRoll, srcAspect, encAspect) * 1.06f
                    EisMode.STANDARD ->
                        maxOf(
                            recUnitScale * 1.12f,
                            GyroStabilizer.computeInscribedScale(encRoll, srcAspect, encAspect) * 1.10f
                        )
                    EisMode.OFF -> recUnitScale
                }
                val encZoom = maxOf(recUnitScale * userZoom, encMinCrop)

                EGL14.eglMakeCurrent(eglDisplay, encoderSurface, encoderSurface, eglContext)
                GLES20.glViewport(0, 0, encWidth, encHeight)
                drawOesQuad(
                    zoom = encZoom,
                    rollRad = encRoll,
                    srcAspect = srcAspect,
                    outAspect = encAspect,
                    shakeX = previewTransform.shakeOffsetX,
                    shakeY = previewTransform.shakeOffsetY
                )
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderSurface, ptsNs)
                EGL14.eglSwapBuffers(eglDisplay, encoderSurface)

                videoCodec?.let { vc ->
                    drainVideo(vc, MediaCodec.BufferInfo(), false)
                }
            }
        }
    }

    private fun drawOesQuad(
        zoom: Float,
        rollRad: Float,
        srcAspect: Float,
        outAspect: Float,
        shakeX: Float,
        shakeY: Float
    ) {
        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform1f(uZoomLoc, zoom)
        GLES20.glUniform1f(uRollRadLoc, rollRad)
        GLES20.glUniform1f(uSrcAspectLoc, srcAspect)
        GLES20.glUniform1f(uOutAspectLoc, outAspect)
        GLES20.glUniform2f(uShakeOffsetLoc, shakeX, shakeY)

        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)
    }

    private fun setupAudio() {
        try {
            val sampleRate = 44100
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return

            val aFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            audioCodec = aCodec

            val rec = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording()
                audioRecord = rec
            } else {
                rec.release()
                aCodec.stop()
                aCodec.release()
                audioCodec = null
            }
        } catch (e: Exception) {
            Log.w(tag, "Audio setup skipped", e)
            audioRecord = null
            audioCodec = null
        }
    }

    private fun startAudioLoop() {
        val rec = audioRecord ?: return
        val aCodec = audioCodec ?: return
        audioThread = Thread {
            val pcmBuf = ByteArray(4096)
            val info = MediaCodec.BufferInfo()
            try {
                while (isRecording.get()) {
                    val read = rec.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
                        val inIdx = aCodec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = aCodec.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(pcmBuf, 0, read)
                            val ptsUs = (totalAudioSamples * 1_000_000L) / 44100L
                            totalAudioSamples += (read / 2)
                            aCodec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                        }
                    }
                    drainAudio(aCodec, info, false)
                }
                val eosIdx = aCodec.dequeueInputBuffer(50_000)
                if (eosIdx >= 0) {
                    val eosPts = (totalAudioSamples * 1_000_000L) / 44100L
                    aCodec.queueInputBuffer(
                        eosIdx,
                        0,
                        0,
                        eosPts,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
                drainAudio(aCodec, info, true)
            } catch (e: Exception) {
                Log.w(tag, "Audio loop ended", e)
            }
        }.apply {
            name = "FioRCam-Audio"
            start()
        }
    }

    private fun drainVideo(vCodec: MediaCodec, info: MediaCodec.BufferInfo, endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var eosRetries = 0
        while (true) {
            val outIdx = vCodec.dequeueOutputBuffer(info, timeoutUs)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++eosRetries > 25) break
                continue
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (videoTrackIndex < 0) {
                        videoTrackIndex = muxer?.addTrack(vCodec.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIdx >= 0) {
                val outBuf = vCodec.getOutputBuffer(outIdx)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                if (outBuf != null && info.size > 0 && !isConfig) {
                    synchronized(muxerLock) {
                        if (muxerStarted && videoTrackIndex >= 0) {
                            if (info.presentationTimeUs <= lastMuxedVideoPtsUs) {
                                info.presentationTimeUs = lastMuxedVideoPtsUs + 1000L
                            }
                            lastMuxedVideoPtsUs = info.presentationTimeUs
                            try {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer?.writeSampleData(videoTrackIndex, outBuf, info)
                                videoSamplesWritten++
                            } catch (e: Exception) {
                                Log.w(tag, "Video sample skipped", e)
                            }
                        }
                    }
                }
                vCodec.releaseOutputBuffer(outIdx, false)
                if (isEos) break
            }
        }
    }

    private fun drainAudio(aCodec: MediaCodec, info: MediaCodec.BufferInfo, endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var eosRetries = 0
        while (true) {
            val outIdx = aCodec.dequeueOutputBuffer(info, timeoutUs)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++eosRetries > 15) break
                continue
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (audioTrackIndex < 0) {
                        audioTrackIndex = muxer?.addTrack(aCodec.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIdx >= 0) {
                val outBuf = aCodec.getOutputBuffer(outIdx)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                if (outBuf != null && info.size > 0 && !isConfig) {
                    synchronized(muxerLock) {
                        if (muxerStarted && audioTrackIndex >= 0) {
                            if (info.presentationTimeUs <= lastMuxedAudioPtsUs) {
                                info.presentationTimeUs = lastMuxedAudioPtsUs + 1000L
                            }
                            lastMuxedAudioPtsUs = info.presentationTimeUs
                            try {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer?.writeSampleData(audioTrackIndex, outBuf, info)
                            } catch (e: Exception) {
                                Log.w(tag, "Audio sample skipped", e)
                            }
                        }
                    }
                }
                aCodec.releaseOutputBuffer(outIdx, false)
                if (isEos) break
            }
        }
    }

    private fun tryStartMuxerLocked() {
        val wantAudio = (audioRecord != null)
        if (!muxerStarted && videoTrackIndex >= 0 && (!wantAudio || audioTrackIndex >= 0)) {
            muxer?.start()
            muxerStarted = true
            /*
             * Request an immediate IDR frame once the muxer starts; without it
             * MPEG4Writer drops frames until the next 2-second keyframe interval.
             */
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                videoCodec?.setParameters(params)
            } catch (_: Exception) {
            }
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        /* EGL_RECORDABLE_ANDROID (0x3142) enables sharing EGLContext with MediaCodec. */
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            eglConfig,
            EGL14.EGL_NO_CONTEXT,
            ctxAttribs,
            0
        )
    }

    private fun initGlResources() {
        val vertexSrc = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform float uZoom;
            uniform float uRollRad;
            uniform float uSrcAspect;
            uniform float uOutAspect;
            uniform vec2 uShakeOffset;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vec2 p = aTexCoord - 0.5;
                vec2 phys = vec2(p.x * uOutAspect, p.y);
                float c = cos(uRollRad);
                float s = sin(uRollRad);
                vec2 rot = vec2(phys.x * c - phys.y * s, phys.x * s + phys.y * c);
                vec2 uv = vec2(rot.x / uSrcAspect, rot.y) / uZoom + 0.5 + uShakeOffset;
                vTexCoord = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        val fragSrc = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        programId = GLES20.glCreateProgram().also { prog ->
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
        }
        aPosLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")
        uZoomLoc = GLES20.glGetUniformLocation(programId, "uZoom")
        uRollRadLoc = GLES20.glGetUniformLocation(programId, "uRollRad")
        uSrcAspectLoc = GLES20.glGetUniformLocation(programId, "uSrcAspect")
        uOutAspectLoc = GLES20.glGetUniformLocation(programId, "uOutAspect")
        uShakeOffsetLoc = GLES20.glGetUniformLocation(programId, "uShakeOffset")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTexId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        return s
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        stopVsyncLoop()
        if (isRecording.get()) stopRecording()
        glHandler.post {
            try { cameraSurfaceTexture?.release() } catch (_: Exception) {}
            cameraSurfaceTexture = null
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                if (displaySurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, displaySurface)
                }
                if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, encoderSurface)
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            glThread.quitSafely()
        }
    }
}
