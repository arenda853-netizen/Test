package com.smartclicker.app.domain.usecase

import com.smartclicker.app.domain.model.GestureEvent
import javax.inject.Inject
import kotlin.random.Random

class NormalizeEventsUseCase @Inject constructor() {
    /** Сортировка по времени и сдвиг к нулю */
    operator fun invoke(events: List<GestureEvent>): List<GestureEvent> {
        val sorted = events.sortedBy { it.timeMs }
        val start = sorted.firstOrNull()?.timeMs ?: return emptyList()
        return sorted.map { it.copy(timeMs = it.timeMs - start) }
    }
}

class CalculateDurationUseCase @Inject constructor() {
    operator fun invoke(events: List<GestureEvent>): Long = events.maxOfOrNull { it.timeMs } ?: 0L
}

class ValidateCoordinatesUseCase @Inject constructor() {
    fun adaptiveScale(x: Float, y: Float, fromW: Int, fromH: Int, toW: Int, toH: Int): Pair<Float, Float> =
        if (fromW <= 0 || fromH <= 0) x to y else (x * toW / fromW) to (y * toH / fromH)

    fun jitter(x: Float, y: Float, px: Int, random: Random): Pair<Float, Float> {
        if (px <= 0) return x to y
        return (x + random.nextInt(-px, px + 1)) to (y + random.nextInt(-px, px + 1))
    }

    fun clamp(x: Float, y: Float, width: Int, height: Int): Pair<Float, Float> =
        x.coerceIn(0f, (width - 2).coerceAtLeast(0).toFloat()) to
            y.coerceIn(0f, (height - 2).coerceAtLeast(0).toFloat())
}
