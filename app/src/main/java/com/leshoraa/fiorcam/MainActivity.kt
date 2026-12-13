/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
@file:Suppress("DEPRECATION")

package com.leshoraa.fiorcam

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.MotionEvent
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.leshoraa.fiorcam.controller.CameraController
import com.leshoraa.fiorcam.model.CameraEngine
import com.leshoraa.fiorcam.model.CameraState
import com.leshoraa.fiorcam.model.MediaRepository
import com.leshoraa.fiorcam.view.CameraViewHolder
import kotlin.math.abs

/**
 * MainActivity - Thin Activity host wiring FioRCam MVC components.
 *
 * Manages Android lifecycle, fullscreen window flags, runtime permissions,
 * and bottom-deck mode-swipe dispatch while delegating camera, GPU, storage,
 * and UI logic to CameraController.
 */
class MainActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {

    private lateinit var views: CameraViewHolder
    private lateinit var controller: CameraController

    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var isSwipeAllowed = false
    private var isSwipeHandled = false

    private val reqPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
        Manifest.permission.READ_EXTERNAL_STORAGE
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        enableFullscreen()

        views = CameraViewHolder(this)
        ViewCompat.setOnApplyWindowInsetsListener(views.root) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(nav.left, 0, nav.right, nav.bottom)
            insets
        }

        controller = CameraController(
            activity = this,
            state = CameraState(),
            engine = CameraEngine(),
            mediaRepo = MediaRepository(applicationContext),
            views = views,
            hasPermissions = ::hasAllPermissions
        )
        controller.initialize()
        views.textureView.surfaceTextureListener = this

        if (!hasAllPermissions()) {
            ActivityCompat.requestPermissions(this, reqPermissions, PERMISSION_REQUEST_CODE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableFullscreen()
    }

    override fun onResume() {
        super.onResume()
        controller.onResume()
    }

    override fun onPause() {
        super.onPause()
        controller.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            controller.onPermissionsGranted()
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        controller.onSurfaceAvailable(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        controller.onSurfaceSizeChanged(width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        controller.onSurfaceDestroyed()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val density = views.density
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeDownX = ev.rawX
                swipeDownY = ev.rawY
                isSwipeHandled = false
                /* Restrict mode swipe to bottom_deck so viewfinder gestures never switch mode. */
                isSwipeAllowed = views.isTouchInsideBottomDeck(ev.rawY)
            }
            MotionEvent.ACTION_MOVE -> {
                if (isSwipeHandled) return true
                if (isSwipeAllowed && !controller.isModeSwipeBlocked && ev.pointerCount == 1) {
                    val dx = ev.rawX - swipeDownX
                    val dy = ev.rawY - swipeDownY
                    if (abs(dx) > 40f * density && abs(dx) > abs(dy) * 1.35f) {
                        isSwipeHandled = true
                        /* Cancel child press so ACTION_UP does not trigger mode label onClick. */
                        val cancelEv = MotionEvent.obtain(ev).apply {
                            action = MotionEvent.ACTION_CANCEL
                        }
                        super.dispatchTouchEvent(cancelEv)
                        cancelEv.recycle()
                        if (dx < 0) controller.stepMode(1) else controller.stepMode(-1)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isSwipeAllowed = false
                if (isSwipeHandled) {
                    isSwipeHandled = false
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun enableFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.statusBars())
    }

    private fun hasAllPermissions(): Boolean =
        reqPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    companion object {
        private const val PERMISSION_REQUEST_CODE = 101
    }
}
