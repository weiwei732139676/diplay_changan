package com.shilapi.xcertplay.evs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo

/**
 * Debug-only helper so the blind-spot overlay can be exercised from adb without driving:
 *
 *   adb shell am broadcast -a com.shilapi.xcertplay.BS_TEST \
 *       --es event LEFT_TURN --ei seconds 8
 *
 * Ignored in non-debuggable builds (release), so it cannot be used on a shipped APK.
 */
class BlindSpotTestReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return
        val raw = intent.getStringExtra("event")?.trim()?.uppercase() ?: return
        val event = BlindSpotEvent.entries.firstOrNull { it.name == raw } ?: return
        val seconds = intent.getIntExtra("seconds", 8).coerceIn(1, 60)
        BlindSpotController.forceTestEvent(event, seconds * 1000L)
    }

    companion object {
        const val ACTION = "com.shilapi.xcertplay.BS_TEST"
    }
}
