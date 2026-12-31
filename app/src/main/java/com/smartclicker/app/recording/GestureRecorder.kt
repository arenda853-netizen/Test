package com.smartclicker.app.recording

import android.os.SystemClock
import android.view.MotionEvent
import com.smartclicker.app.domain.model.GestureEvent
import com.smartclicker.app.domain.model.GestureType
import com.smartclicker.app.domain.model.RecordedScript
import com.smartclicker.app.domain.usecase.CalculateDurationUseCase
import com.smartclicker.app.domain.usecase.NormalizeEventsUseCase
import com.smartclicker.app.utils.Constants
import com.smartclicker.app.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Записывает MotionEvent-ы с оверлея.
 * - Использует getHistoricalX/Y для батчинга (потеря событий при быстром движении)
 - Индексация по pointerId (multi-touch не смешивается)
 * - Счётчик времени с момента старта
 * - Лимиты: предупреждение на 10 мин, авто-стоп на 30 мин
 */
@Singleton
class GestureRecorder @Inject constructor(
    private val normalizeEvents: NormalizeEventsUseCase,
    private val calculateDuration: CalculateDurationUseCase
) {
    interface Listener {
        fun onLongRecordingWarning()
        fun onAutoStop()
    }

    private val scope = CoroutineScope(Dispatchers.Default)
    private var watchdogJob: Job? = null
    private var startMs = 0L
    private var pausedAtMs = 0L
    private var accumulatedPauseMs = 0L
    @Volatile private var recording = false
    @Volatile private var paused = false

    private val _events = mutableListOf<GestureEvent>()
    private var screenWidth = 0
    private var screenHeight = 0
    private var densityDpi = 0

    @Synchronized
    fun start(width: Int, height: Int, dpi: Int, listener: Listener) {
        if (recording) return
        recording = true
        paused = false
        startMs = SystemClock.uptimeMillis()
        accumulatedPauseMs = 0
        screenWidth = width
        screenHeight = height
        densityDpi = dpi
        _events.clear()
        watchdogJob = scope.launch {
            var warned = false
            while (isActive) {
                val elapsed = SystemClock.uptimeMillis() - startMs - accumulatedPauseMs
                if (!warned && elapsed > Constants.LONG_RECORDING_WARNING_MS) {
                    warned = true
                    listener.onLongRecordingWarning()
                }
                if (elapsed > Constants.MAX_RECORDING_DURATION_MS) {
                    listener.onAutoStop()
                    break
                }
                delay(1000)
            }
        }
        Logger.i(Constants.TAG, "Recorder started ${width}x$height")
    }

    @Synchronized
    fun pause() {
        if (recording && !paused) {
            paused = true
            pausedAtMs = SystemClock.uptimeMillis()
        }
    }

    @Synchronized
    fun resume() {
        if (recording && paused) {
            accumulatedPauseMs += SystemClock.uptimeMillis() - pausedAtMs
            paused = false
        }
    }

    /** Вызывается из оверлея на главном потоке; работаем быстро и возвращаем true */
    @Synchronized
    fun onTouchEvent(event: MotionEvent): Boolean {
        if (!recording || paused) return true
        // Защита от OOM: при переполнении — авто-стоп
        if (_events.size >= Constants.MAX_EVENTS_IN_MEMORY) {
            Logger.e(Constants.TAG, "Event buffer overflow, forcing stop")
            return true
        }
        val action = event.actionMasked
        val now = event.eventTime - startMs - accumulatedPauseMs

        when (action) {
            MotionEvent.ACTION_DOWN -> emit(event, 0, GestureType.DOWN, now)
            MotionEvent.ACTION_POINTER_DOWN ->
                emit(event, event.actionIndex, GestureType.POINTER_DOWN, now)
            MotionEvent.ACTION_UP -> emit(event, 0, GestureType.UP, now)
            MotionEvent.ACTION_POINTER_UP ->
                emit(event, event.actionIndex, GestureType.POINTER_UP, now)
            MotionEvent.ACTION_CANCEL -> emit(event, 0, GestureType.CANCEL, now)
            MotionEvent.ACTION_MOVE -> {
                // Батчинг исторических точек — не теряем быстрые движения
                for (h in 0 until event.historySize) {
                    for (i in 0 until event.pointerCount) {
                        emitHistorical(event, i, h)
                    }
                }
                for (i in 0 until event.pointerCount) {
                    emit(event, i, GestureType.MOVE, now)
                }
            }
        }
        return true
    }

    private fun emit(event: MotionEvent, index: Int, type: GestureType, now: Long) {
        _events.add(
            GestureEvent(
                type = type,
                pointerId = event.getPointerId(index),
                x = event.getX(index),
                y = event.getY(index),
                pressure = event.getPressure(index),
                size = event.getSize(index),
                timeMs = now
            )
        )
    }

    private fun emitHistorical(event: MotionEvent, index: Int, h: Int) {
        _events.add(
            GestureEvent(
                type = GestureType.MOVE,
                pointerId = event.getPointerId(index),
                x = event.getHistoricalX(index, h),
                y = event.getHistoricalY(index, h),
                pressure = event.getHistoricalPressure(index, h),
                size = event.getHistoricalSize(index, h),
                timeMs = event.getHistoricalEventTime(h) - startMs - accumulatedPauseMs
            )
        )
    }

    /** Касание, прочитанное напрямую с сенсора (режим Shizuku) */
    @Synchronized
    fun onRawTouch(type: GestureType, pointerId: Int, x: Float, y: Float, time: Long) {
        if (!recording || paused || _events.size >= Constants.MAX_EVENTS_IN_MEMORY) return
        val now = (time - startMs - accumulatedPauseMs).coerceAtLeast(0L)
        _events.add(GestureEvent(type, pointerId, x, y, 1f, 1f, now))
    }

    /** Остановка и сборка нормализованного сценария (иммутабельная копия) */
    @Synchronized
    fun stop(): RecordedScript? {
        if (!recording) return null
        recording = false
        paused = false
        watchdogJob?.cancel()
        watchdogJob = null
        val rawCopy = _events.toList() // иммутабельная копия против ConcurrentModification
        _events.clear()
        if (rawCopy.isEmpty()) {
            Logger.w(Constants.TAG, "Recorder stopped with no events")
            return null
        }
        val normalized = normalizeEvents(rawCopy)
        val duration = calculateDuration(normalized)
        Logger.i(Constants.TAG, "Recorder stopped: ${normalized.size} events, ${duration}ms")
        return RecordedScript(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            densityDpi = densityDpi,
            events = normalized,
            createdAt = System.currentTimeMillis(),
            durationMs = duration
        )
    }

    fun isRecording(): Boolean = recording
}
