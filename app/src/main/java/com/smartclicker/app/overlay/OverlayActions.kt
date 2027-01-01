package com.smartclicker.app.overlay

import android.content.Context
import android.content.Intent

object OverlayActions {
    private const val P = "com.smartclicker.app.action."
    const val ACTION_START_RECORDING = P + "START_RECORDING"
    const val ACTION_PAUSE_RECORDING = P + "PAUSE_RECORDING"
    const val ACTION_RESUME_RECORDING = P + "RESUME_RECORDING"
    const val ACTION_STOP_RECORDING = P + "STOP_RECORDING"
    const val ACTION_DISCARD_RECORDING = P + "DISCARD_RECORDING"
    const val ACTION_START_REPLAY = P + "START_REPLAY"
    const val ACTION_PAUSE_REPLAY = P + "PAUSE_REPLAY"
    const val ACTION_RESUME_REPLAY = P + "RESUME_REPLAY"
    const val ACTION_STOP_REPLAY = P + "STOP_REPLAY"
    const val ACTION_PLAY_SELECTED = P + "PLAY_SELECTED"
    const val ACTION_NEXT_SCRIPT = P + "NEXT_SCRIPT"
    const val EXTRA_SCRIPT_ID = "script_id"

    fun broadcast(context: Context, action: String) {
        context.sendBroadcast(Intent(action).setPackage(context.packageName))
    }
}
