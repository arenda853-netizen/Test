package com.smartclicker.app.domain.state

import com.smartclicker.app.domain.model.RecordedScript
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface RecordingState {
    data object Idle : RecordingState
    data class Recording(val startedAtMs: Long) : RecordingState
    data class Paused(val startedAtMs: Long, val pausedAtMs: Long) : RecordingState
    data class Finished(val script: RecordedScript) : RecordingState
}

sealed interface ReplayState {
    data object Idle : ReplayState
    data class Running(val scriptId: Long, val scriptName: String) : ReplayState
    data class Paused(val scriptId: Long, val scriptName: String) : ReplayState
}

object AppState {
    private val _recording = MutableStateFlow<RecordingState>(RecordingState.Idle)
    private val _replay = MutableStateFlow<ReplayState>(ReplayState.Idle)
    private val _seconds = MutableStateFlow(0L)
    private val _iteration = MutableStateFlow(0)

    val recordingState = _recording.asStateFlow()
    val replayState = _replay.asStateFlow()
    val recordingSeconds = _seconds.asStateFlow()
    val replayIteration = _iteration.asStateFlow()

    fun setRecording(value: RecordingState) { _recording.value = value }
    fun setReplay(value: ReplayState) { _replay.value = value }
    fun setRecordingSeconds(ms: Long) { _seconds.value = ms }
    fun setIteration(value: Int) { _iteration.value = value }
}
