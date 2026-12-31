package com.smartclicker.app.recording

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import com.smartclicker.app.domain.model.GestureEvent
import com.smartclicker.app.domain.model.GestureType
import com.smartclicker.app.domain.model.RecordedScript
import com.smartclicker.app.domain.model.ScaleMode
import com.smartclicker.app.domain.state.AppState
import com.smartclicker.app.domain.state.ReplayState
import com.smartclicker.app.domain.usecase.ValidateCoordinatesUseCase
import com.smartclicker.app.service.SmartClickerAccessibilityService
import com.smartclicker.app.utils.Constants
import com.smartclicker.app.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Движок воспроизведения.
 * - dispatchGesture (API 24+) как основной механизм
 * - Группировка событий pointerId в stroke DOWN→MOVE*→UP
 * - Строки с пересекающимися временными окнами объединяются в один
 *   GestureDescription (до MAX_STROKES_PER_GESTURE), остальные — очередью
 * - Watchdog: нет callback за duration + 1000мс → считаем отменённым, идём дальше
 * - Pause/resume через флаги; мгновенный stop через cancelAndJoin
 * - Сценарий копируется в память при старте — удаление из БД не ломает повтор
 */
@Singleton
class ReplayEngine @Inject constructor(
    private val coordinateValidator: ValidateCoordinatesUseCase
) {
    interface Listener {
        fun onError(message: String)
    }

    private val scope = CoroutineScope(
        Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            Logger.e(Constants.TAG, "ReplayEngine fatal", t)
            AppState.setReplay(ReplayState.Idle)
        }
    )
    private var job: Job? = null
    @Volatile private var paused = false
    private var gestureNumber = 0

    val isRunning: Boolean get() = job?.isActive == true

    /**
     * [screenSize] спрашивается перед каждым жестом: экран мог повернуться после старта.
     * [onInjecting] = true на время инжекта жеста (оверлей не должен ловить касания).
     */
    fun start(
        script: RecordedScript,
        scriptId: Long,
        scriptName: String,
        loopDelayMs: Int,
        jitterPx: Int,
        scaleMode: ScaleMode,
        screenSize: () -> Point,
        listener: Listener,
        onInjecting: (Boolean) -> Unit = {}
    ) {
        if (isRunning) return
        // Копия сценария в памяти: безопасно к удалению/редактированию в БД
        val snapshot = script.copy(events = script.events.toList())
        paused = false
        gestureNumber = 0
        AppState.setReplay(ReplayState.Running(scriptId, scriptName))
        job = scope.launch {
            var iteration = 0
            try {
                val groups = buildGroups(snapshot)
                if (groups.isEmpty()) {
                    listener.onError("empty")
                    return@launch
                }
                delay(START_DELAY_MS) // даём закрыться нашему окну
                while (true) {
                    ensureActive()
                    while (paused) delay(100)
                    iteration++
                    AppState.setIteration(iteration)
                    playOnce(snapshot, groups, jitterPx, scaleMode, screenSize, onInjecting)
                    delay(maxOf(loopDelayMs.toLong(), MIN_LOOP_DELAY_MS))
                }
            } finally {
                AppState.setReplay(ReplayState.Idle)
                AppState.setIteration(0)
                Logger.i(Constants.TAG, "Replay loop finished after $iteration iterations")
            }
        }
    }

    fun pause() {
        if (isRunning) {
            paused = true
            (AppState.replayState.value as? ReplayState.Running)?.let {
                AppState.setReplay(ReplayState.Paused(it.scriptId, it.scriptName))
            }
        }
    }

    fun resume() {
        if (isRunning) {
            paused = false
            (AppState.replayState.value as? ReplayState.Paused)?.let {
                AppState.setReplay(ReplayState.Running(it.scriptId, it.scriptName))
            }
        }
    }

    /** Мгновенная остановка: отмена Job и ожидание завершения */
    suspend fun stop() {
        paused = false
        job?.cancelAndJoin()
        job = null
        AppState.setReplay(ReplayState.Idle)
        AppState.setIteration(0)
        Logger.i(Constants.TAG, "Replay stopped by user")
    }

    private suspend fun playOnce(
        script: RecordedScript,
        groups: List<List<Stroke>>,
        jitterPx: Int,
        scaleMode: ScaleMode,
        screenSize: () -> Point,
        onInjecting: (Boolean) -> Unit
    ) {
        var previousEnd = 0L
        for (group in groups) {
            // Паузы между жестами как при записи
            val groupStart = group.minOf { it.startMs }
            delay((groupStart - previousEnd).coerceAtLeast(0L))
            previousEnd = group.maxOf { it.startMs + it.durationMs }
            while (paused) delay(50)
            val size = awaitOrientation(script, screenSize)
            currentCoroutineContext().ensureActive()
            dispatch(script, group, jitterPx, scaleMode, size, onInjecting)
        }
    }

    /** Не тыкаем вслепую, пока ориентация экрана не совпала с записанной */
    private suspend fun awaitOrientation(script: RecordedScript, screenSize: () -> Point): Point {
        var logged = false
        while (true) {
            val size = screenSize()
            if ((size.x > size.y) == (script.screenWidth > script.screenHeight)) {
                if (!logged) return size
                // Поворот только что случился: система отменяет жест во время анимации
                delay(ROTATION_SETTLE_MS)
                return screenSize()
            }
            if (!logged) {
                Logger.w(Constants.TAG, "Waiting for ${script.screenWidth}x${script.screenHeight} orientation")
                logged = true
            }
            delay(300)
        }
    }

    /** DOWN → MOVE* → UP/CANCEL по pointerId; пересекающиеся по времени — в одну группу */
    private fun buildGroups(script: RecordedScript): List<List<Stroke>> {
        val open = HashMap<Int, MutableList<GestureEvent>>()
        val strokes = mutableListOf<Stroke>()
        fun close(points: List<GestureEvent>) {
            val start = points.first().timeMs
            val duration = (points.last().timeMs - start)
                .coerceIn(Constants.MIN_STROKE_DURATION_MS, MAX_GESTURE_MS)
            strokes.add(Stroke(points, start, duration))
        }
        for (e in script.events) {
            when (e.type) {
                GestureType.DOWN, GestureType.POINTER_DOWN -> open[e.pointerId] = mutableListOf(e)
                GestureType.MOVE -> open[e.pointerId]?.add(e)
                GestureType.UP, GestureType.POINTER_UP -> open.remove(e.pointerId)?.let {
                    it.add(e)
                    close(it)
                }
                // CANCEL относится ко всему жесту целиком
                GestureType.CANCEL -> {
                    open.values.forEach { close(it) }
                    open.clear()
                }
            }
        }
        val groups = mutableListOf<MutableList<Stroke>>()
        var groupEnd = -1L
        for (s in strokes.sortedBy { it.startMs }) {
            val group = groups.lastOrNull()
            if (group != null && s.startMs < groupEnd && group.size < Constants.MAX_STROKES_PER_GESTURE) {
                group.add(s)
                groupEnd = maxOf(groupEnd, s.startMs + s.durationMs)
            } else {
                groups.add(mutableListOf(s))
                groupEnd = s.startMs + s.durationMs
            }
        }
        return groups
    }

    private class Stroke(val points: List<GestureEvent>, val startMs: Long, val durationMs: Long)

    /** Один GestureDescription на группу; ждём onCompleted/onCancelled */
    private suspend fun dispatch(
        script: RecordedScript,
        group: List<Stroke>,
        jitterPx: Int,
        scaleMode: ScaleMode,
        size: Point,
        onInjecting: (Boolean) -> Unit
    ) {
        val service = SmartClickerAccessibilityService.instance ?: run {
            Logger.e(Constants.TAG, "AccessibilityService is null during replay")
            return
        }
        val builder = GestureDescription.Builder()
        val base = group.minOf { it.startMs }
        var total = 0L
        for (s in group) {
            // Один сдвиг на весь жест, иначе джиттер превращает линию в зигзаг
            val (dx, dy) = if (scaleMode == ScaleMode.JITTER) {
                coordinateValidator.jitter(0f, 0f, jitterPx, Random)
            } else 0f to 0f
            val points = s.points.map { e ->
                val (x, y) = coordinateValidator.adaptiveScale(
                    e.x, e.y, script.screenWidth, script.screenHeight, size.x, size.y
                )
                coordinateValidator.clamp(x + dx, y + dy, size.x, size.y)
            }
            val path = Path()
            path.moveTo(points.first().first, points.first().second)
            points.drop(1).forEach { path.lineTo(it.first, it.second) }
            val offset = (s.startMs - base).coerceAtMost(MAX_GESTURE_MS - s.durationMs)
            builder.addStroke(GestureDescription.StrokeDescription(path, offset, s.durationMs))
            total = maxOf(total, offset + s.durationMs)
            Logger.d(
                Constants.TAG,
                "Gesture #${++gestureNumber}: points=${points.size}, duration=${s.durationMs}, " +
                    "start=(${points.first().first},${points.first().second}), " +
                    "end=(${points.last().first},${points.last().second})"
            )
        }
        val gesture = builder.build()

        withContext(Dispatchers.Main) {
            try {
                onInjecting(true)
                delay(OVERLAY_SETTLE_MS)
                val done = withTimeoutOrNull(total + Constants.WATCHDOG_EXTRA_MS) {
                    suspendCancellableCoroutine { cont ->
                        val callback = object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }
                            override fun onCancelled(g: GestureDescription?) {
                                Logger.w(Constants.TAG, "Gesture cancelled by system")
                                if (cont.isActive) cont.resume(false)
                            }
                        }
                        if (!service.dispatchGesture(gesture, callback, Handler(Looper.getMainLooper()))) {
                            Logger.e(Constants.TAG, "dispatchGesture returned false")
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                }
                if (done == null) Logger.w(Constants.TAG, "Gesture watchdog timeout")
            } finally {
                onInjecting(false)
            }
        }
    }

    private companion object {
        const val START_DELAY_MS = 1000L
        const val MIN_LOOP_DELAY_MS = 300L
        const val OVERLAY_SETTLE_MS = 50L
        const val ROTATION_SETTLE_MS = 1500L
        const val MAX_GESTURE_MS = 59_000L
    }
}
