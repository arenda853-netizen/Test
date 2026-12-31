package com.smartclicker.app.recording

import com.smartclicker.app.domain.model.GestureEvent
import com.smartclicker.app.domain.model.GestureType

/** Одно касание одного пальца: от нажатия до отпускания, со временем каждой точки */
class Finger(val points: List<GestureEvent>, val down: Long, var up: Long) {
    val id get() = points.first().pointerId

    /** Положение пальца в момент t (линейно между записанными точками) */
    fun at(t: Long): Pair<Float, Float> {
        val i = points.indexOfFirst { it.timeMs >= t }
        if (i < 0) return points.last().x to points.last().y
        val b = points[i]
        if (i == 0 || b.timeMs == t) return b.x to b.y
        val a = points[i - 1]
        val k = (t - a.timeMs).toFloat() / (b.timeMs - a.timeMs)
        return (a.x + (b.x - a.x) * k) to (a.y + (b.y - a.y) * k)
    }
}

/** Отрезок времени, внутри которого набор пальцев на экране не меняется */
class Segment(val start: Long, val end: Long, val fingers: List<Finger>)

object Timeline {
    private const val STEP_MS = 80L
    private const val SNAP_MS = 10L
    private const val MIN_TOUCH_MS = 100L

    fun fingers(events: List<GestureEvent>): List<Finger> {
        val open = HashMap<Int, MutableList<GestureEvent>>()
        val result = mutableListOf<Finger>()
        fun close(p: List<GestureEvent>) {
            result.add(Finger(p, snap(p.first().timeMs), snap(p.last().timeMs)))
        }
        for (e in events) {
            when (e.type) {
                GestureType.DOWN, GestureType.POINTER_DOWN -> open[e.pointerId] = mutableListOf(e)
                GestureType.MOVE -> open[e.pointerId]?.add(e)
                GestureType.UP, GestureType.POINTER_UP -> open.remove(e.pointerId)?.let {
                    it.add(e)
                    close(it)
                }
                GestureType.CANCEL -> {
                    open.values.forEach { close(it) }
                    open.clear()
                }
            }
        }
        result.sortBy { it.down }
        // Слишком короткий тап удлиняем, не наезжая на следующее нажатие тем же пальцем
        result.forEachIndexed { i, f ->
            val next = result.drop(i + 1).firstOrNull { it.id == f.id }?.down ?: Long.MAX_VALUE
            f.up = maxOf(f.up, minOf(f.down + MIN_TOUCH_MS, next - SNAP_MS), f.down + SNAP_MS)
        }
        return result
    }

    fun segments(fingers: List<Finger>): List<Segment> {
        val cuts = fingers.flatMap { listOf(it.down, it.up) }.distinct().sorted()
        val result = mutableListOf<Segment>()
        for (i in 0 until cuts.size - 1) {
            var t = cuts[i]
            while (t < cuts[i + 1]) {
                val left = cuts[i + 1] - t
                val end = if (left <= STEP_MS * 3 / 2) cuts[i + 1] else t + STEP_MS
                val active = fingers.filter { it.down <= t && it.up >= end }
                if (active.isNotEmpty()) result.add(Segment(t, end, active))
                t = end
            }
        }
        return result
    }

    private fun snap(t: Long) = (t + SNAP_MS / 2) / SNAP_MS * SNAP_MS
}
