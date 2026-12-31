package com.smartclicker.app.recording

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
        AppState.setReplay(ReplayState.Running(scriptId, scriptName))
        job = scope.launch {
            var iteration = 0
            try {
                val segments = Timeline.segments(Timeline.fingers(snapshot.events))
                if (segments.isEmpty()) {
                    listener.onError("empty")
                    return@launch
                }
                delay(START_DELAY_MS) // даём закрыться нашему окну
                while (true) {
                    ensureActive()
                    while (paused) delay(100)
                    iteration++
                    AppState.setIteration(iteration)
                    playOnce(snapshot, segments, jitterPx, scaleMode, screenSize, onInjecting)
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

    /** Палец, который сейчас прижат к экрану инжектом */
    private class Held(var stroke: GestureDescription.StrokeDescription, var x: Float, var y: Float)

    private suspend fun playOnce(
        script: RecordedScript,
        segments: List<Segment>,
        jitterPx: Int,
        scaleMode: ScaleMode,
        screenSize: () -> Point,
        onInjecting: (Boolean) -> Unit
    ) {
        val held = HashMap<Finger, Held>()
        val jitter = HashMap<Finger, Pair<Float, Float>>()
        var size = awaitOrientation(script, screenSize)
        var startedAt = SystemClock.uptimeMillis()
        var number = 0

        fun map(finger: Finger, t: Long): Pair<Float, Float> {
            val (x, y) = finger.at(t)
            val (sx, sy) = coordinateValidator.adaptiveScale(
                x, y, script.screenWidth, script.screenHeight, size.x, size.y
            )
            // Один сдвиг на всё касание, иначе джиттер превращает линию в зигзаг
            val (dx, dy) = jitter.getOrPut(finger) {
                if (scaleMode == ScaleMode.JITTER) coordinateValidator.jitter(0f, 0f, jitterPx, Random)
                else 0f to 0f
            }
            val (cx, cy) = coordinateValidator.clamp(sx + dx, sy + dy, size.x, size.y)
            return cx.roundToInt().toFloat() to cy.roundToInt().toFloat()
        }

        try {
            for (segment in segments) {
                currentCoroutineContext().ensureActive()
                if (held.isEmpty()) {
                    if (paused) {
                        val pausedAt = SystemClock.uptimeMillis()
                        while (paused) delay(50)
                        startedAt += SystemClock.uptimeMillis() - pausedAt
                    }
                    // Пауза между касаниями по расписанию записи
                    delay((startedAt + segment.start - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                    val before = SystemClock.uptimeMillis()
                    size = awaitOrientation(script, screenSize)
                    startedAt += SystemClock.uptimeMillis() - before
                }
                val duration = (segment.end - segment.start).coerceAtLeast(1L)
                val builder = GestureDescription.Builder()
                val next = HashMap<Finger, Held>()
                for (finger in segment.fingers.take(Constants.MAX_STROKES_PER_GESTURE)) {
                    val previous = held[finger]
                    val path = Path()
                    var last = if (previous != null) previous.x to previous.y else map(finger, segment.start)
                    path.moveTo(last.first, last.second)
                    val times = finger.points.map { it.timeMs }
                        .filter { it > segment.start && it < segment.end } + segment.end
                    var moved = false
                    for (t in times) {
                        val point = map(finger, t)
                        if (point != last) {
                            path.lineTo(point.first, point.second)
                            moved = true
                        }
                        last = point
                    }
                    // Путь нулевой длины система не умеет продолжать: дрожь в 1 пиксель
                    if (!moved) {
                        val x = if (last.first % 2f == 0f) last.first + 1f else last.first - 1f
                        last = x.coerceAtLeast(0f) to last.second
                        path.lineTo(last.first, last.second)
                    }
                    val keep = finger.up > segment.end
                    // Android отменяет жест, если новый палец начинается в ту же 0-ю мс,
                    // в которую продолжается уже прижатый: новый ставим на 1 мс позже
                    val delayed = if (held.isNotEmpty() && duration > 1) 1L else 0L
                    val stroke = previous?.stroke?.continueStroke(path, 0, duration, keep)
                        ?: GestureDescription.StrokeDescription(path, delayed, duration - delayed, keep).also {
                            val (x, y) = map(finger, finger.down)
                            val (ex, ey) = map(finger, finger.up)
                            Logger.d(
                                Constants.TAG,
                                "Gesture #${++number}: points=${finger.points.size}, " +
                                    "duration=${finger.up - finger.down}, start=($x,$y), end=($ex,$ey)"
                            )
                        }
                    builder.addStroke(stroke)
                    if (keep) next[finger] = Held(stroke, last.first, last.second)
                }
                withContext(Dispatchers.Main) { onInjecting(true) }
                // Запоминаем до отправки: «Стоп» во время отрезка должен отпустить именно эти штрихи
                held.clear()
                held.putAll(next)
                // При отмене система сама поднимает пальцы: следующий отрезок начнёт их заново
                if (!inject(builder.build(), duration)) held.clear()
                if (held.isEmpty()) withContext(Dispatchers.Main) { onInjecting(false) }
            }
        } finally {
            // «Стоп» посреди удержания: обязательно отпускаем пальцы
            if (held.isNotEmpty()) withContext(NonCancellable) {
                val builder = GestureDescription.Builder()
                held.values.forEach {
                    val path = Path().apply { moveTo(it.x, it.y); lineTo(it.x + 1f, it.y) }
                    builder.addStroke(it.stroke.continueStroke(path, 0, 1, false))
                }
                inject(builder.build(), 1)
            }
            withContext(NonCancellable + Dispatchers.Main) { onInjecting(false) }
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

    /** Отправляет отрезок и ждёт onCompleted/onCancelled. true = выполнен */
    private suspend fun inject(gesture: GestureDescription, duration: Long): Boolean {
        val service = SmartClickerAccessibilityService.instance ?: run {
            Logger.e(Constants.TAG, "AccessibilityService is null during replay")
            return false
        }
        return withContext(Dispatchers.Main) {
            withTimeoutOrNull(duration + Constants.WATCHDOG_EXTRA_MS) {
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
            } ?: false.also { Logger.w(Constants.TAG, "Gesture watchdog timeout") }
        }
    }

    private companion object {
        const val START_DELAY_MS = 1000L
        const val MIN_LOOP_DELAY_MS = 500L
        const val ROTATION_SETTLE_MS = 1500L
    }
}
