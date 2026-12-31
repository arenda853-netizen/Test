package com.smartclicker.app.recording

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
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
import kotlinx.coroutines.delay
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

    fun start(
        script: RecordedScript,
        scriptId: Long,
        scriptName: String,
        loopDelayMs: Int,
        jitterPx: Int,
        scaleMode: ScaleMode,
        targetWidth: Int,
        targetHeight: Int,
        listener: Listener
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            listener.onError("min_android") // строку разрешает вызывающий код
            return
        }
        if (isRunning) return
        // Копия сценария в памяти: безопасно к удалению/редактированию в БД
        val snapshot = script.copy(events = script.events.toList())
        paused = false
        AppState.setReplay(ReplayState.Running(scriptId, scriptName))
        job = scope.launch {
            var iteration = 0
            try {
                while (isActive) {
                    // Обработка паузы
                    while (isActive && paused) delay(100)
                    if (!isActive) break
                    iteration++
                    AppState.setIteration(iteration)
                    playOnce(snapshot, jitterPx, scaleMode, targetWidth, targetHeight, listener)
                    delay(maxOf(loopDelayMs.toLong(), 300L))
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

    /** Мгновенная остановка (<100мс): отмена Job и ожидание завершения */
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
        jitterPx: Int,
        scaleMode: ScaleMode,
        targetWidth: Int,
        targetHeight: Int,
        listener: Listener
    ) {
        val strokes = buildStrokes(script, jitterPx, scaleMode, targetWidth, targetHeight)
        var previousEnd = 0L
        for (group in strokes) {
            if (!isActiveNow()) return
            // Сохраняем паузы между касаниями, как при записи
            val groupStart = group.minOf { it.startMs }
            delay((groupStart - previousEnd).coerceAtLeast(0L))
            previousEnd = group.maxOf { it.startMs + it.durationMs }
            while (paused) delay(50)
            val ok = dispatchWithWatchdog(group)
            if (!ok) {
                Logger.w(Constants.TAG, "dispatchGesture returned false or cancelled; continuing")
            }
        }
    }

    private fun isActiveNow(): Boolean = job?.isActive == true

    /** Строит список групп stroke; каждая группа — один GestureDescription */
    private fun buildStrokes(
        script: RecordedScript,
        jitterPx: Int,
        scaleMode: ScaleMode,
        targetWidth: Int,
        targetHeight: Int
    ): List<List<StrokeData>> {
        // 1. Собираем stroke по каждому pointerId: DOWN/POINTER_DOWN → MOVE* → UP/POINTER_UP
        val strokes = LinkedHashMap<Int, MutableList<GestureEvent>>()
        val result = mutableListOf<MutableList<GestureEvent>>()
        for (e in script.events) {
            when (e.type) {
                GestureType.DOWN, GestureType.POINTER_DOWN -> {
                    strokes[e.pointerId] = mutableListOf(e)
                }
                GestureType.MOVE -> strokes[e.pointerId]?.add(e)
                GestureType.UP, GestureType.POINTER_UP, GestureType.CANCEL -> {
                    strokes[e.pointerId]?.let { seg ->
                        seg.add(e)
                        result.add(seg)
                    }
                    strokes.remove(e.pointerId)
                }
            }
        }
        // 2. Трансформируем координаты и строим StrokeData
        val transformed = result.map { seg ->
            val points = seg.map { e ->
                var (x, y) = e.x to e.y
                if (scaleMode == ScaleMode.ADAPTIVE) {
                    val p = coordinateValidator.adaptiveScale(
                        x, y, script.screenWidth, script.screenHeight, targetWidth, targetHeight
                    )
                    x = p.first; y = p.second
                }
                if (scaleMode == ScaleMode.JITTER) {
                    val p = coordinateValidator.jitter(x, y, jitterPx, Random)
                    x = p.first; y = p.second
                }
                val c = coordinateValidator.clamp(x, y, targetWidth, targetHeight)
                StrokePoint(c.first, c.second, e.timeMs)
            }
            val start = points.first().timeMs
            val end = maxOf(points.last().timeMs, start + Constants.MIN_STROKE_DURATION_MS)
            StrokeData(points, start, (end - start).coerceAtMost(59_000L))
        }

        // 3. Группируем пересекающиеся по времени stroke в один GestureDescription
        val groups = mutableListOf<MutableList<StrokeData>>()
        for (s in transformed.sortedBy { it.points.first().timeMs }) {
            val target = groups.lastOrNull()
            val groupEnd = target?.maxOfOrNull { it.points.first().timeMs + it.durationMs } ?: -1L
            if (target != null && s.points.first().timeMs < groupEnd &&
                target.size < Constants.MAX_STROKES_PER_GESTURE
            ) {
                target.add(s)
            } else {
                groups.add(mutableListOf(s))
            }
        }
        return groups
    }

    private data class StrokePoint(val x: Float, val y: Float, val timeMs: Long)
    private data class StrokeData(val points: List<StrokePoint>, val startMs: Long, val durationMs: Long)

    /** dispatchGesture с watchdog-таймаутом. true = завершён успешно */
    private suspend fun dispatchWithWatchdog(group: List<StrokeData>): Boolean {
        val service = SmartClickerAccessibilityService.instance
        if (service == null) {
            Logger.e(Constants.TAG, "AccessibilityService is null during replay")
            return false
        }
        val builder = GestureDescription.Builder()
        var totalDuration = 0L
        val base = group.minOf { it.startMs }
        for (s in group) {
            val path = Path()
            s.points.forEachIndexed { i, p ->
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            if (s.points.size == 1) path.lineTo(s.points[0].x + 0.5f, s.points[0].y + 0.5f)
            val offset = (s.startMs - base).coerceIn(0L, 59_000L - s.durationMs)
            builder.addStroke(GestureDescription.StrokeDescription(path, offset, s.durationMs))
            totalDuration = maxOf(totalDuration, offset + s.durationMs)
        }
        val gesture = builder.build()

        return withContext(Dispatchers.Main) {
            withTimeoutOrNull(totalDuration + Constants.WATCHDOG_EXTRA_MS) {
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
                    val dispatched = service.dispatchGesture(gesture, callback, Handler(Looper.getMainLooper()))
                    if (!dispatched) {
                        Logger.e(Constants.TAG, "dispatchGesture returned false")
                        if (cont.isActive) cont.resume(false)
                    }
                }
            } ?: run {
                Logger.w(Constants.TAG, "Gesture watchdog timeout (${totalDuration + Constants.WATCHDOG_EXTRA_MS}ms)")
                false
            }
        }
    }
}
