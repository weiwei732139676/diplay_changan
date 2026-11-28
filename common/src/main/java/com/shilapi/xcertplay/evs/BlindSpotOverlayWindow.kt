package com.shilapi.xcertplay.evs

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Independent blind-spot overlay on the instrument-cluster display.
 *
 * Two window implementations are tried in order:
 *  1. [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY] on a display Context created for the
 *     cluster display — DiPlay already holds SYSTEM_ALERT_WINDOW for the centre-screen map card, and
 *     overlay windows are composited above ordinary activity windows, so DiPlay's dashboard window
 *     can stay untouched underneath.
 *  2. a plain [Presentation] with a translucent window as fallback (e.g. overlay permission denied).
 *
 * Nothing is drawn unless an event is active; the window itself is transparent and untouchable.
 */
class BlindSpotOverlayWindow(
    private val context: Context,
    private val display: Display,
    private val controller: BlindSpotController,
) {

    private var overlayView: ClusterBlindSpotSurfaceView? = null
    private var overlayManager: WindowManager? = null
    private var presentation: Presentation? = null

    fun show(): Boolean {
        if (overlayView != null || presentation != null) return true
        if (showAsOverlay()) return true
        return showAsPresentation()
    }

    fun attributes(): String {
        overlayView?.let { view ->
            return "overlay type=${WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY} " +
                "view=${view.width}x${view.height} display=${display.displayId}"
        }
        val attributes = runCatching { presentation?.window?.attributes }.getOrNull()
        return "presentation type=${attributes?.type} flags=0x${Integer.toHexString(attributes?.flags ?: 0)}" +
            " fmt=${attributes?.format} alpha=${attributes?.alpha}"
    }

    fun raise() {
        // Overlay windows already sit above activity windows. The Presentation fallback can be
        // re-ordered through its decor view.
        runCatching { presentation?.window?.decorView?.bringToFront() }
    }

    fun dismiss() {
        overlayView?.let { view ->
            view.controller = null
            runCatching { overlayManager?.removeViewImmediate(view) }
        }
        overlayView = null
        overlayManager = null
        presentation?.let { pres ->
            runCatching { pres.dismiss() }
        }
        presentation = null
    }

    // ------------------------------------------------------------------ overlay window

    private fun showAsOverlay(): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            controller.logOverlay("未授予悬浮窗权限（SYSTEM_ALERT_WINDOW），跳过 overlay 窗口")
            return false
        }
        val added = runCatching {
            val displayContext = context.createDisplayContext(display)
            val manager = displayContext.getSystemService(WindowManager::class.java)
                ?: throw IllegalStateException("no WindowManager")
            val view = ClusterBlindSpotSurfaceView(displayContext).apply { this.controller = controller }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                title = "DiPlay blind spot"
            }
            manager.addView(view, params)
            overlayView = view
            overlayManager = manager
            controller.logOverlay("补盲: surface 渲染器已挂到 overlay 窗口")
            true
        }.getOrElse { error ->
            controller.logOverlay(
                "overlay 窗口添加失败 ${error.javaClass.simpleName}: ${error.message}",
            )
            false
        }
        if (added) {
            controller.logOverlay("overlay 窗口已添加 display=${display.displayId}（TYPE_APPLICATION_OVERLAY）")
        }
        return added
    }

    // ------------------------------------------------------------------ Presentation fallback

    private fun showAsPresentation(): Boolean {
        val shown = runCatching {
            val pres = Presentation(context, display)
            pres.window?.setFormat(PixelFormat.TRANSLUCENT)
            pres.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            pres.window?.setDimAmount(0f)
            pres.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            pres.window?.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            )
            val root = FrameLayout(context).apply { setBackgroundColor(Color.TRANSPARENT) }
            val view = ClusterBlindSpotView(context).apply { this.controller = controller }
            root.addView(view, FrameLayout.LayoutParams(-1, -1))
            pres.setContentView(root)
            pres.setOnDismissListener {
                controller.detachView(view)
                view.controller = null
                controller.onOverlayWindowDismissed(this)
            }
            pres.show()
            presentation = pres
            controller.attachView(view)
            true
        }.getOrElse { error ->
            controller.logOverlay(
                "Presentation 窗口显示失败 ${error.javaClass.simpleName}: ${error.message}",
            )
            false
        }
        if (shown) {
            controller.logOverlay("Presentation 备用窗口已显示 display=${display.displayId}")
        }
        return shown
    }
}
