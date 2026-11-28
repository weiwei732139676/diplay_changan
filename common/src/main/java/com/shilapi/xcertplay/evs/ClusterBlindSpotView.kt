package com.shilapi.xcertplay.evs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View

/**
 * Full-screen transparent overlay (View fallback; the live renderer is
 * [ClusterBlindSpotSurfaceView]). Draws every visible view row of the active event.
 */
class ClusterBlindSpotView(context: Context) : View(context) {

    var controller: BlindSpotController? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val src = Rect()
    private val dst = RectF()
    private var lastLoggedEvent: BlindSpotEvent? = null
    private var lastHeartbeatAt = 0L

    override fun onDraw(canvas: Canvas) {
        val controller = controller ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHeartbeatAt >= 1000L) {
            lastHeartbeatAt = now
            val event = controller.activeEvent
            val visible = event?.let { e -> controller.layout(e)?.views?.count { it.visible } } ?: -1
            controller.logViewDraw(
                "补盲: view onDraw size=${width}x${height} running=${controller.isRunning} " +
                    "event=$event visibleViews=$visible",
            )
        }
        if (!controller.isRunning) return
        val event = controller.activeEvent ?: return
        if (lastLoggedEvent != event) {
            lastLoggedEvent = event
            controller.onOverlayDraw(event, width, height)
        }
        val layout = controller.layout(event) ?: return
        val scaleX = width.toFloat() / BlindSpotSettings.CANVAS_W
        val scaleY = height.toFloat() / BlindSpotSettings.CANVAS_H
        try {
            for (view in layout.views) {
                if (!view.visible) continue
                val frame = controller.frame(view.camera) ?: continue
                if (frame.isRecycled) continue
                val rect = BlindSpotSettings.dstRect(view)
                dst.set(rect.left * scaleX, rect.top * scaleY, rect.right * scaleX, rect.bottom * scaleY)
                src.set(cropRect(view, frame.width, frame.height))
                drawRotated(canvas, frame, src, dst, view.rotation)
            }
        } catch (error: Throwable) {
            controller.logViewDraw("补盲: draw 异常 ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun cropRect(view: BlindSpotView, width: Int, height: Int): Rect {
        val crop = BlindSpotSettings.sanitizeCrop(view.cropX, view.cropY, view.cropW, view.cropH)
        val baseW = BlindSpotSettings.BASE_W.toFloat()
        val baseH = BlindSpotSettings.BASE_H.toFloat()
        val left = (crop[0] * width / baseW).toInt().coerceIn(0, width - 1)
        val top = (crop[1] * height / baseH).toInt().coerceIn(0, height - 1)
        val right = ((crop[0] + crop[2]) * width / baseW).toInt().coerceIn(left + 1, width)
        val bottom = ((crop[1] + crop[3]) * height / baseH).toInt().coerceIn(top + 1, height)
        return Rect(left, top, right, bottom)
    }

    /**
     * Crop first, then position/scale into [box], then rotate the whole scaled rect around its
     * own centre (no fitting, no left anchoring).
     */
    private fun drawRotated(canvas: Canvas, frame: Bitmap, source: Rect, box: RectF, rotation: Int) {
        val degrees = ((rotation % 360) + 360) % 360
        if (degrees == 0) {
            canvas.drawBitmap(frame, source, box, paint)
            return
        }
        canvas.save()
        canvas.rotate(degrees.toFloat(), box.centerX(), box.centerY())
        canvas.drawBitmap(frame, source, box, paint)
        canvas.restore()
    }
}
