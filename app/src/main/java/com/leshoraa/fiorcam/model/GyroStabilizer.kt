/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.model

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tanh

/**
 * GyroStabilizer - Hardware gyroscope + accelerometer horizon lock and
 * orientation tracker.
 * @context: Application context used to acquire SensorManager.
 *
 * Fuses 200 Hz hardware gyroscope roll velocity with gravity acceleration via
 * a complementary filter, smooths angular compensation with a critically damped
 * spring, and computes the exact minimum inscribed-rectangle zoom factor so
 * rotated frames never expose black borders.
 */
class GyroStabilizer(context: Context) : SensorEventListener {

    data class FrameTransform(
        val rollRad: Float,
        val minCropScale: Float,
        val shakeOffsetX: Float,
        val shakeOffsetY: Float
    )

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var isStarted = false
    private var activeMode: EisMode = EisMode.OFF

    /* Sensor fusion state (updated on sensor thread, read atomically via lock). */
    private val stateLock = Any()
    private var lastGyroNs = 0L
    private var hasGravity = false
    private var gravityX = 0f
    private var gravityY = 9.81f
    private var gravityZ = 0f
    private var fusedRollRad = 0f

    /* Critically-damped spring state for smooth horizon rotation (GYRO mode). */
    private var smoothedRollRad = 0f
    private var rollVelocity = 0f
    private var lockedBaseRollRad = 0f

    /* High-pass gimbal state for X/Y/micro-roll shake suppression (EIS ON mode). */
    private var eisRawX = 0f
    private var eisRawY = 0f
    private var eisRawRoll = 0f
    private var eisSmoothX = 0f
    private var eisSmoothY = 0f
    private var eisSmoothRoll = 0f

    /* High-pass filtered micro-shake translation for GYRO mode. */
    private var shakeX = 0f
    private var shakeY = 0f

    /* Hysteresis orientation state (Portrait / Landscape Left / Landscape Right). */
    private var currentOrientation = DeviceOrientation.PORTRAIT
    private var onOrientationChanged: ((DeviceOrientation) -> Unit)? = null

    val hasHardwareGyro: Boolean
        get() = gyroSensor != null

    fun setOrientationListener(listener: (DeviceOrientation) -> Unit) {
        onOrientationChanged = listener
    }

    /**
     * start() - Register accelerometer (for orientation) and gyroscope when
     * STANDARD (X/Y EIS) or GYRO (Horizon Lock) mode is active.
     * @mode: Active EisMode determining sensor sampling and stabilization model.
     */
    fun start(mode: EisMode) {
        if (isStarted && activeMode == mode) return
        stop()
        isStarted = true
        activeMode = mode
        lastGyroNs = 0L

        val needGyro = (mode != EisMode.OFF)
        accelSensor?.let {
            val rate = if (mode == EisMode.GYRO) {
                SensorManager.SENSOR_DELAY_GAME
            } else {
                SensorManager.SENSOR_DELAY_UI
            }
            sensorManager.registerListener(this, it, rate)
        }
        if (needGyro) {
            gyroSensor?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
    }

    fun stop() {
        if (!isStarted) return
        sensorManager.unregisterListener(this)
        isStarted = false
        activeMode = EisMode.OFF
        synchronized(stateLock) {
            lastGyroNs = 0L
            rollVelocity = 0f
            eisRawX = 0f
            eisRawY = 0f
            eisRawRoll = 0f
            eisSmoothX = 0f
            eisSmoothY = 0f
            eisSmoothRoll = 0f
            shakeX = 0f
            shakeY = 0f
        }
    }

    /**
     * lockHorizonForOrientation() - Anchor the target horizon angle to the
     * current portrait/landscape orientation when recording or preview begins.
     */
    fun lockHorizonForOrientation(orientation: DeviceOrientation) {
        synchronized(stateLock) {
            lockedBaseRollRad = when (orientation) {
                DeviceOrientation.PORTRAIT -> 0f
                DeviceOrientation.LANDSCAPE_LEFT -> (PI * 0.5).toFloat()
                DeviceOrientation.LANDSCAPE_RIGHT -> (-PI * 0.5).toFloat()
            }
            smoothedRollRad = wrapAngle(fusedRollRad - lockedBaseRollRad)
            rollVelocity = 0f
            shakeX = 0f
            shakeY = 0f
        }
    }

    /**
     * sampleTransform() - Compute smoothed roll angle, minimum inscribed crop
     * scale, and micro-shake offset for the active OpenGL frame.
     * @srcAspect:   Source camera aspect ratio in upright portrait UV (W/H).
     * @outAspect:   Target viewport/encoder aspect ratio (W/H).
     * @isFrontCam:  True when front camera is active (mirrors roll sign).
     *
     * Return: FrameTransform consumed directly by GpuCameraPipeline vertex shader.
     */
    fun sampleTransform(
        srcAspect: Float,
        outAspect: Float,
        isFrontCam: Boolean
    ): FrameTransform {
        return when (activeMode) {
            EisMode.OFF -> FrameTransform(0f, 1.0f, 0f, 0f)
            EisMode.STANDARD -> sampleStandardEis(srcAspect, outAspect, isFrontCam)
            EisMode.GYRO -> sampleGyroHorizonLock(srcAspect, outAspect, isFrontCam)
        }
    }

    /**
     * sampleStandardEis() - Low-crop (1.12x) 3-axis X/Y/micro-roll gimbal EIS.
     *
     * Cancels vertical pitch and horizontal yaw hand shake using soft tanh
     * saturation inside a 5% UV border so deliberate pans never hit a hard stop.
     */
    private fun sampleStandardEis(
        srcAspect: Float,
        outAspect: Float,
        isFrontCam: Boolean
    ): FrameTransform {
        val sx: Float
        val sy: Float
        val sr: Float
        synchronized(stateLock) {
            val maxUv = 0.046f
            val maxRoll = 0.052f
            val targetX = maxUv * tanh((eisRawX / maxUv).toDouble()).toFloat()
            val targetY = maxUv * tanh((eisRawY / maxUv).toDouble()).toFloat()
            val targetR = maxRoll * tanh((eisRawRoll / maxRoll).toDouble()).toFloat()

            eisSmoothX += (targetX - eisSmoothX) * 0.42f
            eisSmoothY += (targetY - eisSmoothY) * 0.42f
            eisSmoothRoll += (targetR - eisSmoothRoll) * 0.35f

            sx = if (isFrontCam) -eisSmoothX else eisSmoothX
            sy = eisSmoothY
            sr = if (isFrontCam) eisSmoothRoll else -eisSmoothRoll
        }

        val rotCrop = computeInscribedScale(sr, srcAspect, outAspect)
        val minCrop = max(1.12f, rotCrop * 1.10f)
        return FrameTransform(
            rollRad = sr,
            minCropScale = minCrop,
            shakeOffsetX = sx,
            shakeOffsetY = sy
        )
    }

    private fun sampleGyroHorizonLock(
        srcAspect: Float,
        outAspect: Float,
        isFrontCam: Boolean
    ): FrameTransform {
        val targetDelta: Float
        val curShakeX: Float
        val curShakeY: Float
        synchronized(stateLock) {
            val rawDelta = wrapAngle(fusedRollRad - lockedBaseRollRad)
            /*
             * Critically-damped spring (omega = 22 rad/s, dt ~= 1/60 s):
             * tracks deliberate phone rotation smoothly while rejecting hand jitter.
             */
            val dt = 1f / 60f
            val omega = 22.0f
            val err = wrapAngle(rawDelta - smoothedRollRad)
            val accel = omega * omega * err - 2f * omega * rollVelocity
            rollVelocity += accel * dt
            smoothedRollRad = wrapAngle(smoothedRollRad + rollVelocity * dt)
            targetDelta = smoothedRollRad

            /* Gentle exponential decay returns shake offset to center cleanly. */
            shakeX *= 0.88f
            shakeY *= 0.88f
            curShakeX = shakeX
            curShakeY = shakeY
        }

        /*
         * Rotating UV coordinates by -theta counter-rotates the rendered image
         * by +theta, cancelling physical phone roll to keep the horizon level.
         */
        val signedRoll = if (isFrontCam) targetDelta else -targetDelta
        val baseCrop = computeInscribedScale(signedRoll, srcAspect, outAspect)
        /* Add 6% safety margin for micro-shake translation without exposing edges. */
        val minCrop = baseCrop * 1.06f
        return FrameTransform(
            rollRad = signedRoll,
            minCropScale = minCrop,
            shakeOffsetX = curShakeX,
            shakeOffsetY = curShakeY
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> handleAccelerometer(event.values)
            Sensor.TYPE_GYROSCOPE -> handleGyroscope(event.values, event.timestamp)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun handleAccelerometer(values: FloatArray) {
        val ax = values[0]
        val ay = values[1]
        val az = values[2]

        var newOrientation: DeviceOrientation? = null
        synchronized(stateLock) {
            if (!hasGravity) {
                gravityX = ax
                gravityY = ay
                gravityZ = az
                hasGravity = true
                if (hypot(ax.toDouble(), ay.toDouble()) > 2.5) {
                    fusedRollRad = atan2(ax.toDouble(), ay.toDouble()).toFloat()
                }
            } else {
                val alpha = 0.15f
                gravityX += alpha * (ax - gravityX)
                gravityY += alpha * (ay - gravityY)
                gravityZ += alpha * (az - gravityZ)
            }

            val xyMag = hypot(gravityX.toDouble(), gravityY.toDouble()).toFloat()
            if (xyMag > 3.2f) {
                val deg = Math.toDegrees(atan2(gravityX.toDouble(), gravityY.toDouble())).toFloat()
                /* Hysteresis bands prevent flickering near the 45-degree boundary. */
                val next = when (currentOrientation) {
                    DeviceOrientation.PORTRAIT -> when {
                        deg > 58f -> DeviceOrientation.LANDSCAPE_LEFT
                        deg < -58f -> DeviceOrientation.LANDSCAPE_RIGHT
                        else -> DeviceOrientation.PORTRAIT
                    }
                    DeviceOrientation.LANDSCAPE_LEFT -> when {
                        deg < 32f && deg > -58f -> DeviceOrientation.PORTRAIT
                        deg < -58f -> DeviceOrientation.LANDSCAPE_RIGHT
                        else -> DeviceOrientation.LANDSCAPE_LEFT
                    }
                    DeviceOrientation.LANDSCAPE_RIGHT -> when {
                        deg > -32f && deg < 58f -> DeviceOrientation.PORTRAIT
                        deg > 58f -> DeviceOrientation.LANDSCAPE_LEFT
                        else -> DeviceOrientation.LANDSCAPE_RIGHT
                    }
                }
                if (next != currentOrientation) {
                    currentOrientation = next
                    newOrientation = next
                }

                /* Complementary drift correction when gyro is inactive or running. */
                val accRoll = atan2(gravityX.toDouble(), gravityY.toDouble()).toFloat()
                if (activeMode != EisMode.GYRO || lastGyroNs == 0L) {
                    fusedRollRad = accRoll
                } else {
                    fusedRollRad = wrapAngle(fusedRollRad + 0.04f * wrapAngle(accRoll - fusedRollRad))
                }
            }
        }

        newOrientation?.let { orient ->
            onOrientationChanged?.invoke(orient)
        }
    }

    private fun handleGyroscope(values: FloatArray, timestampNs: Long) {
        synchronized(stateLock) {
            if (lastGyroNs != 0L) {
                val dt = ((timestampNs - lastGyroNs) * 1e-9f).coerceIn(0f, 0.05f)
                if (activeMode == EisMode.STANDARD) {
                    /*
                     * Leaky high-pass integrator (tau = 0.28s): absorbs rapid
                     * vertical (pitch) and horizontal (yaw) hand tremors while
                     * letting intentional panning glide smoothly back to center.
                     */
                    val decayXY = exp((-dt / 0.28f).toDouble()).toFloat()
                    val decayRoll = exp((-dt / 0.24f).toDouble()).toFloat()
                    eisRawX = (eisRawX + values[1] * dt * 0.72f) * decayXY
                    eisRawY = (eisRawY - values[0] * dt * 0.50f) * decayXY
                    eisRawRoll = (eisRawRoll + values[2] * dt * 0.75f) * decayRoll
                } else if (activeMode == EisMode.GYRO) {
                    /*
                     * Positive CCW roll around +Z (out of screen) increases both
                     * gyro values[2] and atan2(gx, gy) in the same positive direction.
                     */
                    fusedRollRad = wrapAngle(fusedRollRad + values[2] * dt)

                    /* High-frequency pitch/yaw micro-shake compensation (clamped to +/-2.5% UV). */
                    shakeX = (shakeX + values[1] * dt * 0.18f).coerceIn(-0.025f, 0.025f)
                    shakeY = (shakeY - values[0] * dt * 0.18f).coerceIn(-0.025f, 0.025f)
                }
            }
            lastGyroNs = timestampNs
        }
    }

    companion object {
        /**
         * computeInscribedScale() - Minimum zoom factor that keeps all 4 corners
         * of a rotated outAspect rectangle strictly inside a srcAspect frame.
         */
        fun computeInscribedScale(rollRad: Float, srcAspect: Float, outAspect: Float): Float {
            val c = abs(cos(rollRad.toDouble())).toFloat()
            val s = abs(sin(rollRad.toDouble())).toFloat()
            val scaleX = (outAspect * c + s) / srcAspect.coerceAtLeast(0.1f)
            val scaleY = outAspect * s + c
            return max(scaleX, scaleY).coerceAtLeast(1.0f)
        }

        private fun wrapAngle(rad: Float): Float {
            var a = rad
            val twoPi = (2.0 * PI).toFloat()
            val pi = PI.toFloat()
            while (a > pi) a -= twoPi
            while (a < -pi) a += twoPi
            return a
        }
    }
}
