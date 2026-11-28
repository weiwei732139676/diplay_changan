package com.shilapi.xcertplay.evs

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.nio.ByteBuffer

/**
 * EVS preview for the blind-spot feature.
 *
 * Everything here comes from the verified evs-probe pipeline (see docs/EVS-BLINDSPOT-*):
 *  - binder service `ca.car.evs`, interface token `changan.car.evs.ICarEvsCoreService`
 *  - `register(pkgName)` only compares the string, so the whitelisted names are tried in order
 *  - `subscribe(regId, 1001)`, `send(1002)` and wait ~700 ms, then
 *    `sendBool(1001, surface, {cameraType = 4}, false)` with a 1920×1080 RGBA Surface
 *  - the quad stream is one 1920×1080 frame; each camera is a 960×540 cell
 *
 * Performance: only the cells needed by the current event are copied out of the ImageReader
 * buffer ([requestedCameras]). A single-view event copies 2 MB/frame instead of 8 MB, and the
 * overlay then uploads a 960×540 texture instead of a 1920×1080 one. No frame-rate cap: while a
 * view is visible it is updated on every frame the service delivers.
 */
class EvsCapture(
    private val onCell: (camera: Int, bitmap: Bitmap, width: Int, height: Int) -> Unit,
    private val onState: (String) -> Unit,
) {

    @Volatile
    var running = false
        private set

    /** Quad frames received since start (all four cells arrive in one frame). */
    @Volatile
    var frames = 0
        private set

    @Volatile
    var authName = ""
        private set

    @Volatile
    var lastError = ""
        private set

    /**
     * Bitmask of cameras (0=front, 1=rear, 2=left, 3=right) to copy out of each frame.
     * 0 means "nobody is looking": frames are drained and closed without touching memory.
     */
    @Volatile
    var requestedCameras = 0

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var core: EvsCore? = null
    private var regId = -1
    private var reader: ImageReader? = null
    private val cellBitmaps = arrayOfNulls<Bitmap>(CELL_COUNT)
    private var pad: ByteBuffer? = null
    private var rowBuffer: ByteArray? = null
    private var lastFrameAt = 0L

    private val firstFrameWatchdog = Runnable {
        if (!running || frames > 0) return@Runnable
        lastError = "首帧超时"
        onState(stateText())
        scheduleReopen(RETRY_MS)
    }

    private val retry = Runnable { if (running) openStream() }
    private val startAfterStop = Runnable { if (running) startPreview() }

    fun start() {
        if (running) return
        running = true
        frames = 0
        lastError = ""
        val worker = HandlerThread("diplay-evs").apply { start() }
        thread = worker
        val next = Handler(worker.looper)
        handler = next
        next.post { openStream() }
    }

    fun stop() {
        if (!running) return
        running = false
        handler?.removeCallbacksAndMessages(null)
        runCatching { core?.send(EvsCore.DVR_STOP_PREVIEW_CMD, null, null) }
        closeReader()
        val worker = thread
        thread = null
        handler = null
        runCatching { worker?.quitSafely() }
        val current = core
        if (current != null && regId >= 0) {
            runCatching { current.unregister(regId) }
        }
        core = null
        regId = -1
        recycleBitmaps()
        onState(stateText())
    }

    fun stateText(): String = when {
        !running -> "未启动"
        lastError.isNotEmpty() -> lastError
        frames > 0 -> "EVS $authName · $frames 帧"
        else -> "EVS 连接中…"
    }

    // ------------------------------------------------------------------ open sequence

    private fun openStream() {
        if (!running) return
        if (core == null) {
            val next = EvsCore { message -> Log.i(TAG, message) }
            if (!runCatching { next.bind() }.getOrDefault(false)) {
                lastError = "EVS 服务不可用"
                onState(stateText())
                scheduleReopen(RETRY_MS)
                return
            }
            var id = -1
            var name = ""
            for (candidate in AUTH_CANDIDATES) {
                val result = runCatching { next.register(candidate, android.os.Binder()) }
                    .getOrDefault(-1)
                if (result >= 0) {
                    id = result
                    name = candidate
                    break
                }
            }
            if (id < 0) {
                lastError = "EVS 注册被拒"
                onState(stateText())
                scheduleReopen(RETRY_MS)
                return
            }
            regId = id
            authName = name
            core = next
            Log.i(TAG, "registered as $name regId=$id")
            runCatching { next.subscribe(regId, EvsCore.DVR_START_PREVIEW_CMD) }
        }
        lastError = ""
        onState(stateText())
        runCatching { core?.send(EvsCore.DVR_STOP_PREVIEW_CMD, null, null) }
        handler?.removeCallbacks(startAfterStop)
        handler?.postDelayed(startAfterStop, SETTLE_MS)
    }

    private fun startPreview() {
        if (!running) return
        val surface = ensureReader() ?: return
        val result = runCatching {
            core?.sendBool(
                EvsCore.DVR_START_PREVIEW_CMD,
                surface,
                intArrayOf(EvsCore.DVR_CAMERA_ALL),
                0,
            )
        }
        if (result.isFailure) {
            lastError = "1001 发送失败"
            onState(stateText())
            scheduleReopen(RETRY_MS)
            return
        }
        handler?.removeCallbacks(firstFrameWatchdog)
        handler?.postDelayed(firstFrameWatchdog, FIRST_FRAME_TIMEOUT_MS)
    }

    private fun scheduleReopen(delayMs: Long) {
        handler?.removeCallbacks(retry)
        handler?.postDelayed(retry, delayMs)
    }

    // ------------------------------------------------------------------ frames

    private fun ensureReader() = reader?.surface ?: run {
        val images = runCatching {
            ImageReader.newInstance(FRAME_W, FRAME_H, PixelFormat.RGBA_8888, MAX_IMAGES)
        }.getOrNull()
        if (images == null) {
            lastError = "ImageReader 创建失败"
            onState(stateText())
            scheduleReopen(RETRY_MS)
            return null
        }
        reader = images
        images.setOnImageAvailableListener({ available ->
            val image = runCatching { available.acquireLatestImage() }.getOrNull()
                ?: return@setOnImageAvailableListener
            try {
                frames++
                lastFrameAt = android.os.SystemClock.elapsedRealtime()
                if (requestedCameras != 0) copyRequestedCells(image)
                if (frames == 1) onState(stateText())
            } catch (error: Throwable) {
                lastError = "帧处理失败 ${error.message}"
            } finally {
                runCatching { image.close() }
            }
        }, handler)
        images.surface
    }

    private fun copyRequestedCells(image: Image) {
        val plane = image.planes.firstOrNull() ?: return
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val frameWidth = image.width
        val frameHeight = image.height
        if (pixelStride != 4) {
            lastError = "pixelStride=$pixelStride"
            return
        }
        val cellWidth = frameWidth / 2
        val cellHeight = frameHeight / 2
        if (cellWidth <= 0 || cellHeight <= 0) return
        val cellRowBytes = cellWidth * 4
        var padded = pad
        if (padded == null || padded.capacity() < cellRowBytes * cellHeight) {
            padded = ByteBuffer.allocateDirect(cellRowBytes * cellHeight)
            pad = padded
        }
        var row = rowBuffer
        if (row == null || row.size < cellRowBytes) {
            row = ByteArray(cellRowBytes)
            rowBuffer = row
        }
        for (camera in 0 until CELL_COUNT) {
            if (requestedCameras and (1 shl camera) == 0) continue
            val column = camera % 2
            val rowIndex = camera / 2
            val bitmap = cellBitmaps[camera] ?: run {
                val created = Bitmap.createBitmap(cellWidth, cellHeight, Bitmap.Config.ARGB_8888)
                cellBitmaps[camera] = created
                created
            }
            padded.clear()
            for (y in 0 until cellHeight) {
                val position = (rowIndex * cellHeight + y) * rowStride + column * cellWidth * 4
                if (position + cellRowBytes > buffer.capacity()) break
                buffer.position(position)
                buffer.get(row, 0, cellRowBytes)
                padded.put(row, 0, cellRowBytes)
            }
            padded.flip()
            if (padded.remaining() != cellRowBytes * cellHeight) {
                lastError = "行跨距 $rowStride 处理失败"
                continue
            }
            bitmap.copyPixelsFromBuffer(padded)
            onCell(camera, bitmap, cellWidth, cellHeight)
        }
    }

    private fun closeReader() {
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { reader?.close() }
        reader = null
    }

    private fun recycleBitmaps() {
        for (index in cellBitmaps.indices) {
            runCatching { cellBitmaps[index]?.recycle() }
            cellBitmaps[index] = null
        }
        pad = null
        rowBuffer = null
    }

    companion object {
        private const val TAG = "DiPlay-Evs"
        private const val FRAME_W = 1920
        private const val FRAME_H = 1080
        private const val MAX_IMAGES = 2
        private const val CELL_COUNT = 4
        private const val SETTLE_MS = 700L
        private const val FIRST_FRAME_TIMEOUT_MS = 3000L
        private const val RETRY_MS = 5000L

        /**
         * Names from the head unit's evsauth_config.json. DiPlay's own package is not on that
         * list, so the whitelisted names are borrowed in order; registering only compares the
         * string, it does not touch the other apps.
         */
        private val AUTH_CANDIDATES = listOf(
            "com.shihab.diplay.hudtest",
            "com.shihab.diplay",
            "com.incall.dvr",
            "com.incall.live",
            "com.incall.evs.manager",
            "com.changan.evstool",
            "com.incall.apps.carcamera",
            "com.incall.dvr.share",
        )
    }
}
