package com.smartclicker.app.service

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.smartclicker.app.domain.state.AppState
import com.smartclicker.app.domain.state.ReplayState
import com.smartclicker.app.overlay.OverlayActions
import com.smartclicker.app.utils.Constants
import com.smartclicker.app.utils.Logger
import dagger.hilt.android.AndroidEntryPoint

/**
 * Служба специальных возможностей:
 * - канал воспроизведения жестов (dispatchGesture, API 24+)
 * - источник метаданных о событиях интерфейса (клики, скроллы) во время записи
 *
 * ВАЖНО: raw MotionEvent через Accessibility API не выдаётся — это ограничение
 * платформы. Координаты касаний собирает прозрачный touchable-оверлей (вариант B,
 * экспериментальный) в связке с этими метаданными. Подробности — в README.
 */
@AndroidEntryPoint
class SmartClickerAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SmartClickerAccessibilityService? = null
            private set

        fun isServiceEnabled(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Logger.i(Constants.TAG, "AccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // Метаданные событий UI: логируем в период записи, саму запись ведёт GestureRecorder
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                Logger.d(Constants.TAG, "A11y event: ${AccessibilityEvent.eventTypeToString(event.eventType)} " +
                    "pkg=${event.packageName} cls=${event.className}")
            }
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START,
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
                Logger.d(Constants.TAG, "Touch interaction: ${AccessibilityEvent.eventTypeToString(event.eventType)}")
            }
        }
    }

    /** «Громкость вниз» останавливает повтор, даже когда панель пропускает касания */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN ||
            AppState.replayState.value is ReplayState.Idle
        ) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            OverlayActions.broadcast(this, OverlayActions.ACTION_STOP_REPLAY)
        }
        return true
    }

    override fun onInterrupt() {
        Logger.w(Constants.TAG, "AccessibilityService interrupted")
    }

    override fun onDestroy() {
        instance = null
        Logger.i(Constants.TAG, "AccessibilityService destroyed")
        super.onDestroy()
    }
}
