package com.shilapi.xcertplay.evs

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.ref.WeakReference

/**
 * Drives the blind-spot overlay: reads the vehicle state every 100 ms, picks the event layout,
 * and tells the EVS capture when to run. Frames and layouts are pushed to every attached
 * [ClusterBlindSpotView]; nothing is ever drawn as text on the cluster.
 *
 * Event priority (verified by evs-probe): reverse > hazard > both turn signals > single side.
 * Release is debounced by 2 s because a turn signal blinks.
 *
 * Everything worth knowing ends up in [BlindSpotRuntime] (settings page) and, when the host
 * passes a logger, in the exported DiPlay log.
 */
class BlindSpotController(
    private val context: Context,
    private val log: (String) -> Unit = {},
) {

    /** Latest cell bitmap per camera (ordinal order). */
    private val cameraFrames = arrayOfNulls<Bitmap>(CAMERA_COUNT)

    fun frame(camera: BlindSpotCamera): Bitmap? = cameraFrames[camera.ordinal]

    @Volatile
    var status: String = "未启动"
        private set

    @Volatile
    var activeEvent: BlindSpotEvent? = null
        private set

    /** Manual gesture event (2/3/4 fingers up); another swipe of the same count closes it. */
    @Volatile
    var gestureEvent: BlindSpotEvent? = null
        private set

    @Volatile
    var forcedEvent: BlindSpotEvent? = null
        private set

    private var forcedUntil = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val views = ArrayList<WeakReference<ClusterBlindSpotView>>()
    private val layouts = HashMap<BlindSpotEvent, BlindSpotLayout>()
    private var capture: EvsCapture? = null
    private var running = false
    private var releaseAt = 0L
    private var lastLoggedFrames = 0
    private var overlayWindow: BlindSpotOverlayWindow? = null
    private var overlayRetryScheduled = false

    val isRunning: Boolean get() = running

    fun layout(event: BlindSpotEvent): BlindSpotLayout? = layouts[event]

    /** Called by the CarPlay gesture layer. Swiping the same finger count again closes it. */
    fun toggleGestureEvent(event: BlindSpotEvent) {
        if (!running) return
        val next = if (gestureEvent == event) null else event
        gestureEvent = next
        log("补盲: 手势事件=${next?.name ?: "无"}")
        handler.post { handleState() }
    }

    fun start() {
        if (running) return
        running = true
        activeInstance = this
        reloadLayouts()
        BlindSpotRuntime.reset()
        com.shilapi.xcertplay.daynight.CarDataMonitor.start(context)
        log("补盲: 控制器启动")
        val next = EvsCapture(
            onCell = { camera, bitmap, width, height ->
                if (camera in cameraFrames.indices) cameraFrames[camera] = bitmap
                val framesNow = captureFrames()
                handler.post {
                    BlindSpotRuntime.frames = framesNow
                    invalidateViews()
                }
                if (shouldLogFrame()) {
                    log("补盲: EVS 帧=$framesNow cell=${width}x${height} camera=$camera")
                }
            },
            onState = { text ->
                status = text
                BlindSpotRuntime.status = text
                BlindSpotRuntime.authName = capture?.authName ?: ""
                log("补盲: EVS 状态 ${text}")
                handler.post { invalidateViews() }
            },
        )
        capture = next
        next.start()
        handler.post(poll)
        BlindSpotSettings.listener = { reloadLayouts() }
        next.requestedCameras = 0
    }

    fun stop() {
        if (!running) return
        running = false
        if (activeInstance === this) activeInstance = null
        handler.removeCallbacksAndMessages(null)
        BlindSpotSettings.listener = null
        capture?.stop()
        capture = null
        cameraFrames.fill(null)
        activeEvent = null
        gestureEvent = null
        status = "未启动"
        BlindSpotRuntime.reset()
        overlayWindow?.let { runCatching { it.dismiss() } }
        overlayWindow = null
        com.shilapi.xcertplay.daynight.CarDataMonitor.stop()
        log("补盲: 控制器停止")
    }

    /**
     * (Re)creates the independent cluster overlay window. Called on start and whenever DiPlay
     * rebuilds its own dashboard window so the camera layer stays above it.
     */
    fun refreshOverlayWindow() {
        if (!running) return
        handler.post {
            overlayWindow?.let { runCatching { it.dismiss() } }
            overlayWindow = null
            ensureOverlayWindow()
        }
    }

    internal fun logOverlay(message: String) {
        log(message)
    }

    internal fun logViewDraw(message: String) {
        log(message)
    }

    internal fun onOverlayWindowDismissed(window: BlindSpotOverlayWindow) {
        if (overlayWindow === window) {
            overlayWindow = null
            log("补盲: 独立 overlay 窗口被关闭")
        }
    }

    private fun ensureOverlayWindow() {
        if (!running || overlayWindow != null) return
        val display = findClusterDisplay()
        if (display == null) {
            if (!overlayRetryScheduled) {
                overlayRetryScheduled = true
                handler.postDelayed({
                    overlayRetryScheduled = false
                    ensureOverlayWindow()
                }, 2000L)
            }
            return
        }
        val window = BlindSpotOverlayWindow(context, display, this)
        overlayWindow = window
        val shown = runCatching {
            window.show()
            true
        }.getOrDefault(false)
        if (shown) {
            log("补盲: 独立 overlay 窗口已显示 display=${display.displayId} ${window.attributes()}")
            // A freshly created window is not picked up by incall until the projection state
            // is re-asserted (evs-probe does the same after creating its mirror window).
            runCatching {
                com.shilapi.xcertplay.InCallClusterBridge.reassertProjection(context)
            }.onFailure { log("补盲: reassert 失败 ${it.javaClass.simpleName}") }
        } else {
            overlayWindow = null
            if (!overlayRetryScheduled) {
                overlayRetryScheduled = true
                handler.postDelayed({
                    overlayRetryScheduled = false
                    ensureOverlayWindow()
                }, 2000L)
            }
            log("补盲: 独立 overlay 窗口显示失败")
        }
    }

    /** Instrument display: a non-default, landscape display that is switched on. */
    private fun findClusterDisplay(): android.view.Display? {
        val manager = context.getSystemService(android.hardware.display.DisplayManager::class.java)
            ?: return null
        val candidates = ArrayList<android.view.Display>()
        candidates.addAll(
            manager.getDisplays(android.hardware.display.DisplayManager.DISPLAY_CATEGORY_PRESENTATION),
        )
        candidates.addAll(manager.displays.toList())
        val point = android.graphics.Point()
        for (display in candidates) {
            if (display.displayId == android.view.Display.DEFAULT_DISPLAY) continue
            display.getRealSize(point)
            if (display.state == android.view.Display.STATE_ON && point.x >= 800 && point.y >= 400 && point.x > point.y) {
                return display
            }
        }
        return null
    }

    private val renderers = ArrayList<WeakReference<ClusterBlindSpotSurfaceView>>()

    /** SurfaceView renderer attached inside the projected dashboard window. */
    fun attachRenderer(view: ClusterBlindSpotSurfaceView) {
        renderers.removeAll { it.get() == null || it.get() === view }
        renderers.add(WeakReference(view))
        BlindSpotRuntime.attachedViews = renderers.count { it.get() != null }
        log("补盲: SurfaceView 渲染器挂到仪表窗口（共 ${BlindSpotRuntime.attachedViews} 个）")
    }

    fun detachRenderer(view: ClusterBlindSpotSurfaceView) {
        renderers.removeAll { it.get() == null || it.get() === view }
        BlindSpotRuntime.attachedViews = renderers.count { it.get() != null }
    }

    fun attachView(view: ClusterBlindSpotView) {
        views.removeAll { it.get() == null || it.get() === view }
        views.add(WeakReference(view))
        BlindSpotRuntime.attachedViews = views.count { it.get() != null }
        log("补盲: overlay 挂到仪表窗口（共 ${BlindSpotRuntime.attachedViews} 个）")
        view.invalidate()
    }

    fun detachView(view: ClusterBlindSpotView) {
        views.removeAll { it.get() == null || it.get() === view }
        BlindSpotRuntime.attachedViews = views.count { it.get() != null }
    }

    fun reloadLayouts() {
        for (event in BlindSpotEvent.entries) {
            layouts[event] = BlindSpotSettings.load(context, event)
        }
        // Visible cameras may have changed while the event is still active.
        activeEvent?.let { event -> capture?.requestedCameras = visibleCamerasMask(event) }
        invalidateViews()
    }

    /** Bitmask of cameras that the given event actually shows; 0 = nothing to capture. */
    private fun visibleCamerasMask(event: BlindSpotEvent): Int {
        val layout = layouts[event] ?: return 0
        var mask = 0
        for (view in layout.views) {
            if (view.visible) mask = mask or (1 shl view.camera.ordinal)
        }
        return mask
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            handleState()
            handler.postDelayed(this, POLL_MS)
        }
    }

    private fun handleState() {
        val state = com.shilapi.xcertplay.daynight.CarDataMonitor.snapshot
        val forced = forcedEvent
        if (forced != null && SystemClock.elapsedRealtime() >= forcedUntil) forcedEvent = null
        val vehicleEvent = when {
            forced != null && SystemClock.elapsedRealtime() < forcedUntil -> forced
            state.gearRaw == GEAR_REVERSE -> BlindSpotEvent.REVERSE
            state.hazard -> BlindSpotEvent.HAZARD
            state.turnLeft && state.turnRight -> BlindSpotEvent.HAZARD
            state.turnLeft -> BlindSpotEvent.LEFT_TURN
            state.turnRight -> BlindSpotEvent.RIGHT_TURN
            else -> null
        }
        // A real vehicle event outranks the manual gesture and clears it: the gesture shares
        // the same single-event slot as the lights, so when the light goes off nothing returns.
        if (vehicleEvent != null && gestureEvent != null) {
            gestureEvent = null
            log("补盲: 手势事件被车辆事件 ${vehicleEvent.name} 取代")
        }
        val candidate = vehicleEvent ?: gestureEvent
        val now = SystemClock.elapsedRealtime()
        if (candidate != null) {
            releaseAt = 0L
            if (candidate != activeEvent) {
                activeEvent = candidate
                capture?.requestedCameras = visibleCamerasMask(candidate)
                overlayWindow?.raise()
                BlindSpotRuntime.event = candidate
                log(
                    "补盲: 事件=${candidate.name} " +
                        "left=${state.turnLeft} right=${state.turnRight} " +
                        "hazard=${state.hazard} gearRaw=${state.gearRaw} " +
                        "帧=${captureFrames()}",
                )
                invalidateViews()
            }
        } else if (activeEvent != null) {
            if (releaseAt == 0L) {
                releaseAt = now + RELEASE_DEBOUNCE_MS
            } else if (now >= releaseAt) {
                activeEvent = null
                capture?.requestedCameras = 0
                BlindSpotRuntime.event = null
                releaseAt = 0L
                log("补盲: 事件=无（2s 防抖结束）")
                invalidateViews()
            }
        }
    }

    /** Diagnostics: called by the overlay view on the first draw of each event. */
    internal fun onOverlayDraw(event: BlindSpotEvent, viewWidth: Int, viewHeight: Int) {
        val layout = layouts[event]
        val parts = StringBuilder()
        var visible = 0
        if (layout != null) {
            for (view in layout.views) {
                if (!view.visible) continue
                visible++
                val frame = cameraFrames[view.camera.ordinal]
                parts.append(view.camera.name)
                    .append(':')
                    .append(if (frame != null) "${frame.width}x${frame.height}" else "none")
                    .append(' ')
            }
        }
        log("补盲: 开始绘制 event=$event view=${viewWidth}x${viewHeight} visible=$visible frames=[$parts]")
    }

    private fun captureFrames(): Int = capture?.frames ?: 0

    private fun shouldLogFrame(): Boolean {
        val frames = captureFrames()
        if (frames == 1) {
            lastLoggedFrames = 1
            return true
        }
        if (frames - lastLoggedFrames >= FRAME_LOG_STEP) {
            lastLoggedFrames = frames
            return true
        }
        return false
    }

    private fun invalidateViews() {
        if (views.isEmpty()) return
        val iterator = views.iterator()
        while (iterator.hasNext()) {
            val view = iterator.next().get()
            if (view == null) {
                iterator.remove()
            } else {
                view.invalidate()
            }
        }
    }

    companion object {
        @Volatile
        private var activeInstance: BlindSpotController? = null

        /** Debug-only: force an event for a while so the overlay can be verified from adb. */
        fun forceTestEvent(event: BlindSpotEvent, durationMs: Long) {
            activeInstance?.let { controller ->
                controller.forcedEvent = event
                controller.forcedUntil = SystemClock.elapsedRealtime() + durationMs
            }
        }

        private const val POLL_MS = 100L
        private const val RELEASE_DEBOUNCE_MS = 0L
        private const val FRAME_LOG_STEP = 150
        private const val CAMERA_COUNT = 4
        /** Raw 0x21410320[19]: 8 = R. */
        private const val GEAR_REVERSE = 8
    }
}
