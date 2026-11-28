package com.shilapi.xcertplay.evs

import android.content.Context
import android.graphics.Rect
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings → 补盲（EVS 视角）。
 *
 * Geometry rules (2026-11-25, driver's spec):
 *  - one base size for every view: fill the visible height (1920×610), 16:9 → 1084×610.
 *  - position (x,y) places that base rect on the 1920×720 canvas.
 *  - crop (cropX,cropY,cropW,cropH) selects a region INSIDE the base rect, in base pixels.
 *    Default = 0,0,1084,610 (no crop). The visible rect starts at (x+cropX, y+cropY).
 *  - scale multiplies the CROPPED size; rotation turns the scaled rect around its centre.
 *  - an event owns a LIST of views: the same camera can be added several times and each row can
 *    be deleted; each row keeps its own visible/x/y/scale/rotation/crop.
 *  - overlap with CarPlay cards / porthole / the car's own screen is deliberately not handled.
 */
enum class BlindSpotEvent(val storageKey: String) {
    LEFT_TURN("left_turn"),
    RIGHT_TURN("right_turn"),
    HAZARD("hazard"),
    REVERSE("reverse"),

    /** Manual gestures on the CarPlay screen; each has its own saved layout. */
    GESTURE_TWO_UP("gesture_two_up"),
    GESTURE_THREE_UP("gesture_three_up"),
    GESTURE_FOUR_UP("gesture_four_up"),
    ;

    companion object {
        fun fromKey(key: String): BlindSpotEvent? = entries.firstOrNull { it.storageKey == key }
    }
}

/** Camera order is also the order used by the add-view dialog and the default layouts. */
enum class BlindSpotCamera {
    FRONT,
    REAR,
    LEFT,
    RIGHT,
    ;

    /**
     * Source rectangle inside the 1920×1080 four-camera frame:
     * top-left = front, top-right = rear, bottom-left = left, bottom-right = right.
     */
    fun srcRect(frameW: Int, frameH: Int): Rect {
        val cellW = frameW / 2
        val cellH = frameH / 2
        return when (this) {
            FRONT -> Rect(0, 0, cellW, cellH)
            REAR -> Rect(cellW, 0, frameW, cellH)
            LEFT -> Rect(0, cellH, cellW, frameH)
            RIGHT -> Rect(cellW, cellH, frameW, frameH)
        }
    }
}

/** One row of an event's view table. */
data class BlindSpotView(
    val camera: BlindSpotCamera,
    val visible: Boolean,
    val x: Int,
    val y: Int,
    val scale: Float,
    /** 0 / 90 / 270 / 180, around the centre of the scaled (cropped) rect. */
    val rotation: Int = 0,
    /** Crop inside the 1084×610 base rect, in base pixels (0 width/height = full base). */
    val cropX: Int = 0,
    val cropY: Int = 0,
    val cropW: Int = 0,
    val cropH: Int = 0,
)

data class BlindSpotLayout(val views: List<BlindSpotView>)

object BlindSpotSettings {

    const val CANVAS_W = 1920

    /** The physically visible part of the 1920×720 panel (bottom 110 px sit behind the bezel). */
    const val VISIBLE_H = 610
    const val CANVAS_H = 720

    const val SCALE_MIN = 0.2f
    const val SCALE_MAX = 2f
    const val SCALE_DEFAULT = 1f

    /** Dropdown order asked by the driver. */
    val ROTATION_DEGREES = intArrayOf(0, 90, 270, 180)

    /**
     * One base size for every camera: fill the visible height (610) and keep the source's 16:9
     * aspect, so the default view is "centred fill" of the visible area (418,0 · 1084×610).
     */
    val BASE_H: Int = VISIBLE_H
    val BASE_W: Int = (VISIBLE_H * 16f / 9f).roundToInt()

    private const val PREFS = "blindspot"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_EVENT = "selected_event"
    private const val KEY_LAYOUT_PREFIX = "layout_"

    /** Starts the EVS preview with the CarPlay session when enabled. */
    fun loadEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun saveEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled).apply()
        enabledListener?.invoke(enabled)
    }

    /** Hot toggle hook: the running CarPlay screen starts/stops the overlay without a reconnect. */
    @Volatile
    var enabledListener: ((Boolean) -> Unit)? = null

    fun loadSelectedEvent(context: Context): BlindSpotEvent {
        val key = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_EVENT, null)
        return BlindSpotEvent.fromKey(key ?: "") ?: BlindSpotEvent.LEFT_TURN
    }

    fun saveSelectedEvent(context: Context, event: BlindSpotEvent) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_EVENT, event.storageKey).apply()
    }

    /** Default geometry for one camera: centred fill, no crop. */
    fun defaultView(camera: BlindSpotCamera): BlindSpotView = BlindSpotView(
        camera = camera,
        visible = false,
        x = (CANVAS_W - BASE_W) / 2,
        y = (VISIBLE_H - BASE_H) / 2,
        scale = SCALE_DEFAULT,
        cropW = BASE_W,
        cropH = BASE_H,
    )

    /** Used by the "add view" button: a new row is visible right away. */
    fun newView(camera: BlindSpotCamera): BlindSpotView = defaultView(camera).copy(visible = true)

    private fun sideBySideViews(): List<BlindSpotView> {
        val scale = CANVAS_W.toFloat() / (2f * BASE_W)
        val width = (BASE_W * scale).roundToInt()
        val height = (BASE_H * scale).roundToInt()
        val y = (VISIBLE_H - height) / 2
        return listOf(
            BlindSpotView(
                camera = BlindSpotCamera.LEFT, visible = true, x = 0, y = y, scale = scale,
                cropW = BASE_W, cropH = BASE_H,
            ),
            BlindSpotView(
                camera = BlindSpotCamera.RIGHT, visible = true, x = width, y = y, scale = scale,
                cropW = BASE_W, cropH = BASE_H,
            ),
        )
    }

    fun defaultLayout(event: BlindSpotEvent): BlindSpotLayout = when (event) {
        BlindSpotEvent.LEFT_TURN -> BlindSpotLayout(
            listOf(defaultView(BlindSpotCamera.LEFT).copy(visible = true)),
        )
        BlindSpotEvent.RIGHT_TURN -> BlindSpotLayout(
            listOf(defaultView(BlindSpotCamera.RIGHT).copy(visible = true)),
        )
        BlindSpotEvent.HAZARD, BlindSpotEvent.REVERSE -> BlindSpotLayout(sideBySideViews())
        // Gestures start from another event's default layout, then keep their own copy.
        BlindSpotEvent.GESTURE_TWO_UP -> defaultLayout(BlindSpotEvent.LEFT_TURN)
        BlindSpotEvent.GESTURE_THREE_UP -> defaultLayout(BlindSpotEvent.RIGHT_TURN)
        BlindSpotEvent.GESTURE_FOUR_UP -> defaultLayout(BlindSpotEvent.HAZARD)
    }

    fun load(context: Context, event: BlindSpotEvent): BlindSpotLayout {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAYOUT_PREFIX + event.storageKey, null) ?: return defaultLayout(event)
        return runCatching { parse(raw) }.getOrNull() ?: defaultLayout(event)
    }

    fun save(context: Context, event: BlindSpotEvent, layout: BlindSpotLayout) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAYOUT_PREFIX + event.storageKey, toJson(layout).toString()).apply()
        listener?.invoke()
    }

    fun reset(context: Context, event: BlindSpotEvent): BlindSpotLayout {
        val layout = defaultLayout(event)
        save(context, event, layout)
        return layout
    }

    /** Hot-apply hook: the board re-reads the layouts and redraws without a reconnect. */
    @Volatile
    var listener: (() -> Unit)? = null

    fun sanitizeScale(scale: Float): Float = scale.coerceIn(SCALE_MIN, SCALE_MAX)

    fun sanitizeRotation(rotation: Int): Int =
        if (rotation in ROTATION_DEGREES) rotation else 0

    /** X/Y are deliberately unrestricted: negative values and values beyond the canvas are valid. */
    fun sanitizeX(x: Int): Int = x

    fun sanitizeY(y: Int): Int = y

    /** Crop is always kept inside the 1084×610 base rect. */
    fun sanitizeCrop(x: Int, y: Int, w: Int, h: Int): IntArray {
        val width = if (w <= 0) BASE_W else w.coerceIn(1, BASE_W)
        val height = if (h <= 0) BASE_H else h.coerceIn(1, BASE_H)
        val left = x.coerceIn(0, BASE_W - width)
        val top = y.coerceIn(0, BASE_H - height)
        return intArrayOf(left, top, width, height)
    }

    fun sanitizeView(view: BlindSpotView): BlindSpotView {
        val crop = sanitizeCrop(view.cropX, view.cropY, view.cropW, view.cropH)
        return view.copy(
            x = sanitizeX(view.x),
            y = sanitizeY(view.y),
            scale = sanitizeScale(view.scale),
            rotation = sanitizeRotation(view.rotation),
            cropX = crop[0],
            cropY = crop[1],
            cropW = crop[2],
            cropH = crop[3],
        )
    }

    /**
     * Destination rect on the 1920×720 canvas: base rect at (x,y), crop selects a region inside
     * it, scale multiplies the cropped size. The rect starts at (x + cropX, y + cropY).
     */
    fun dstRect(view: BlindSpotView): Rect {
        val scale = sanitizeScale(view.scale)
        val crop = sanitizeCrop(view.cropX, view.cropY, view.cropW, view.cropH)
        val left = view.x + crop[0]
        val top = view.y + crop[1]
        val width = (crop[2] * scale).roundToInt()
        val height = (crop[3] * scale).roundToInt()
        return Rect(left, top, left + width, top + height)
    }

    // ------------------------------------------------------------------ persistence

    private fun toJson(layout: BlindSpotLayout): JSONObject = JSONObject().apply {
        put("cropUnit", "base")
        put("views", JSONArray().apply {
            for (view in layout.views) {
                val normalized = sanitizeView(view)
                put(JSONObject().apply {
                    put("camera", normalized.camera.name)
                    put("visible", normalized.visible)
                    put("x", normalized.x)
                    put("y", normalized.y)
                    put("scale", normalized.scale.toDouble())
                    put("rotation", normalized.rotation)
                    put("cropX", normalized.cropX)
                    put("cropY", normalized.cropY)
                    put("cropW", normalized.cropW)
                    put("cropH", normalized.cropH)
                })
            }
        })
    }

    private fun parse(raw: String): BlindSpotLayout {
        val json = JSONObject(raw)
        // New format: {"cropUnit":"base","views":[...]}
        val viewsArray = json.optJSONArray("views")
        if (viewsArray != null) {
            val views = ArrayList<BlindSpotView>(viewsArray.length())
            for (index in 0 until viewsArray.length()) {
                val item = viewsArray.optJSONObject(index) ?: continue
                val camera = BlindSpotCamera.entries
                    .firstOrNull { it.name == item.optString("camera") } ?: continue
                views.add(
                    sanitizeView(
                        BlindSpotView(
                            camera = camera,
                            visible = item.optBoolean("visible", true),
                            x = item.optInt("x", 0),
                            y = item.optInt("y", 0),
                            scale = item.optDouble("scale", 1.0).toFloat(),
                            rotation = item.optInt("rotation", 0),
                            cropX = item.optInt("cropX", 0),
                            cropY = item.optInt("cropY", 0),
                            cropW = item.optInt("cropW", 0),
                            cropH = item.optInt("cropH", 0),
                        ),
                    ),
                )
            }
            return BlindSpotLayout(views)
        }
        // Legacy format: one object per camera name, crop values in percent (no cropUnit).
        val legacyCrop = json.optString("cropUnit").isEmpty()
        val views = ArrayList<BlindSpotView>()
        for (camera in BlindSpotCamera.entries) {
            val item = json.optJSONObject(camera.name) ?: continue
            val base = defaultView(camera)
            val rawCropX = item.optInt("cropX", 0)
            val rawCropY = item.optInt("cropY", 0)
            val rawCropW = item.optInt("cropW", 0)
            val rawCropH = item.optInt("cropH", 0)
            val crop = if (legacyCrop) {
                sanitizeCrop(
                    rawCropX * BASE_W / 100,
                    rawCropY * BASE_H / 100,
                    rawCropW.coerceAtLeast(1) * BASE_W / 100,
                    rawCropH.coerceAtLeast(1) * BASE_H / 100,
                )
            } else {
                sanitizeCrop(rawCropX, rawCropY, rawCropW, rawCropH)
            }
            views.add(
                sanitizeView(
                    BlindSpotView(
                        camera = camera,
                        visible = item.optBoolean("visible", base.visible),
                        x = item.optInt("x", base.x),
                        y = item.optInt("y", base.y),
                        scale = item.optDouble("scale", base.scale.toDouble()).toFloat(),
                        rotation = item.optInt("rotation", 0),
                        cropX = crop[0],
                        cropY = crop[1],
                        cropW = crop[2],
                        cropH = crop[3],
                    ),
                ),
            )
        }
        return BlindSpotLayout(views)
    }
}
