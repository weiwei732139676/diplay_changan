package com.shilapi.xcertplay.evs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * Independent camera renderer for the cluster overlay.
 *
 * A [SurfaceView] with its OWN render thread: it locks the surface, clears it to transparent and
 * draws the visible camera rectangles, entirely off the main thread. That is the "separate
 * rendering" requirement — DiPlay's dashboard window is never invalidated or redrawn by us.
 *
 * It also avoids the View-invalidation path that never fired for a WindowManager overlay window
 * on this head unit (the window had HAS_DRAWN but onDraw was never called again).
 */
class ClusterBlindSpotSurfaceView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    @Volatile
    var controller: BlindSpotController? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val src = Rect()
    private val dst = RectF()
    private val rotatedDst = RectF()
    private var renderThread: Thread? = null
    private var running = false
    private var lastLogAt = 0L
    private var lastLoggedEvent: BlindSpotEvent? = null

    init {
        holder.addCallback(this)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        setZOrderOnTop(true)
        setZOrderMediaOverlay(true)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        val thread = Thread(this, "diplay-blindspot-render")
        renderThread = thread
        thread.start()
        controller?.logViewDraw("补盲: surface 创建，渲染线程启动")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        renderThread?.let { thread ->
            runCatching { thread.join(500) }
        }
        renderThread = null
        controller?.logViewDraw("补盲: surface 销毁，渲染线程退出")
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        controller?.logViewDraw("补盲: surface 尺寸 ${width}x${height} fmt=$format")
    }

    override fun run() {
        val controller = controller ?: return
        controller.logViewDraw("补盲: 渲染线程开始")
        var empty = false
        while (running) {
            val event = controller.activeEvent
            // Idle: nothing to show. Clear the surface once, then park without touching it.
            if (event == null && empty) {
                SystemClock.sleep(50L)
                continue
            }
            val canvas = runCatching { holder.lockCanvas() }.getOrNull()
            if (canvas == null) {
                SystemClock.sleep(16L)
                continue
            }
            try {
                if (event == null) {
                    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                    empty = true
                } else {
                    empty = false
                    drawFrame(canvas, controller)
                }
            } catch (error: Throwable) {
                controller.logViewDraw("补盲: 渲染异常 ${error.javaClass.simpleName}: ${error.message}")
                Log.w("DiPlay-BlindSpot", "render failed", error)
                SystemClock.sleep(50L)
            } finally {
                runCatching { holder.unlockCanvasAndPost(canvas) }
            }
        }
    }

    /** Source sub-rect of one cell according to the slot's crop percens. */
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

    private fun drawFrame(canvas: Canvas, controller: BlindSpotController) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val event = controller.activeEvent ?: return
        if (lastLoggedEvent != event) {
            lastLoggedEvent = event
            controller.onOverlayDraw(event, width, height)
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastLogAt >= 2000L) {
            lastLogAt = now
            val frame = controller.frame(BlindSpotCamera.LEFT)
            controller.logViewDraw(
                "补盲: surface 渲染中 size=${width}x${height} event=$event leftFrame=${frame?.width}x${frame?.height}",
            )
        }
        val layout = controller.layout(event) ?: return
        val scaleX = width.toFloat() / BlindSpotSettings.CANVAS_W
        val scaleY = height.toFloat() / BlindSpotSettings.CANVAS_H
        for (view in layout.views) {
            if (!view.visible) continue
            val frame = controller.frame(view.camera) ?: continue
            if (frame.isRecycled) continue
            val rect = BlindSpotSettings.dstRect(view)
            dst.set(rect.left * scaleX, rect.top * scaleY, rect.right * scaleX, rect.bottom * scaleY)
            src.set(cropRect(view, frame.width, frame.height))
            drawRotated(canvas, frame, src, dst, view.rotation)
        }
    }

    /** Same geometry as the View renderer: slot box fixed, rotation fitted and left-aligned. */
    /**
     * Draw order asked by the driver: crop the source first, then position/scale it into [box],
     * and finally rotate the whole scaled rectangle around ITS OWN centre. The picture fills the
     * box (no fitting, no left anchoring), so 90°/270° simply extend outside the box.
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
