package com.shilapi.xcertplay.evs

/**
 * Cross-Activity status for diagnostics: the CarPlay host activity runs the EVS capture while
 * the settings page (same process) shows what is going on. Volatile fields only — no logic here.
 */
object BlindSpotRuntime {
    /** Human-readable EVS state, e.g. "EVS com.incall.dvr · 312 帧" or "EVS 服务不可用". */
    @Volatile
    var status: String = "未启动"

    @Volatile
    var frames: Int = 0

    @Volatile
    var authName: String = ""

    /** Currently shown event, null when nothing is on screen. */
    @Volatile
    var event: BlindSpotEvent? = null

    /** Number of dashboard windows that grabbed the overlay view. */
    @Volatile
    var attachedViews: Int = 0

    fun reset() {
        status = "未启动"
        frames = 0
        authName = ""
        event = null
        attachedViews = 0
    }
}
