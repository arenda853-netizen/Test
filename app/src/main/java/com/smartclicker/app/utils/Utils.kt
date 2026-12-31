package com.smartclicker.app.utils

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import android.view.WindowManager

object Constants {
    const val TAG = "SmartClicker"
    const val NOTIFICATION_ID = 1001
    const val LONG_RECORDING_WARNING_MS = 10 * 60 * 1000L
    const val MAX_RECORDING_DURATION_MS = 30 * 60 * 1000L
    const val MAX_EVENTS_IN_MEMORY = 200_000
    const val MIN_STROKE_DURATION_MS = 100L
    const val MAX_STROKES_PER_GESTURE = 10
    const val WATCHDOG_EXTRA_MS = 1000L
    const val STATE_PREFS = "state"
    const val KEY_FORWARD = "forward_touches"
}

object Logger {
    fun d(tag: String, msg: String) { Log.d(tag, msg) }
    fun i(tag: String, msg: String) { Log.i(tag, msg) }
    fun w(tag: String, msg: String) { Log.w(tag, msg) }
    fun e(tag: String, msg: String, t: Throwable? = null) { Log.e(tag, msg, t) }
}

fun Context.windowManager(): WindowManager =
    getSystemService(Context.WINDOW_SERVICE) as WindowManager

/** Реальный размер экрана с учётом текущего поворота */
@Suppress("DEPRECATION")
fun Context.displaySize(): Point {
    val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    return Point().also { display.getRealSize(it) }
}

@Suppress("DiscouragedApi", "InternalInsetResource")
fun Context.statusBarHeight(): Int {
    val id = resources.getIdentifier("status_bar_height", "dimen", "android")
    return if (id > 0) resources.getDimensionPixelSize(id) else 0
}
