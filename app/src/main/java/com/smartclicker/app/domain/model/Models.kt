package com.smartclicker.app.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class GestureType { DOWN, POINTER_DOWN, MOVE, UP, POINTER_UP, CANCEL }

@Serializable
data class GestureEvent(
    val type: GestureType,
    val pointerId: Int,
    val x: Float,
    val y: Float,
    val pressure: Float,
    val size: Float,
    val timeMs: Long
)

@Serializable
data class RecordedScript(
    val screenWidth: Int,
    val screenHeight: Int,
    val densityDpi: Int,
    val events: List<GestureEvent>,
    val createdAt: Long,
    val durationMs: Long
) {
    val gestureCount: Int
        get() = events.count { it.type == GestureType.DOWN || it.type == GestureType.POINTER_DOWN }
}

enum class ScaleMode(val key: String) {
    EXACT("exact"), ADAPTIVE("adaptive"), JITTER("jitter");

    companion object {
        fun fromKey(key: String?): ScaleMode = entries.firstOrNull { it.key == key } ?: EXACT
    }
}

data class Script(
    val id: Long,
    val name: String,
    val description: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val durationMs: Long,
    val gestureCount: Int,
    val tags: List<String>,
    val loopDelayMs: Int,
    val jitterPx: Int,
    val scaleMode: ScaleMode,
    val isFavorite: Boolean,
    val jsonPath: String?
)
