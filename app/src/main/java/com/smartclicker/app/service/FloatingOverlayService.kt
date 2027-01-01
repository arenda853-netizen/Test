package com.smartclicker.app.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.smartclicker.app.R
import com.smartclicker.app.domain.model.ScaleMode
import com.smartclicker.app.domain.model.Script
import com.smartclicker.app.data.repository.ScriptRepository
import com.smartclicker.app.domain.state.AppState
import com.smartclicker.app.domain.state.RecordingState
import com.smartclicker.app.domain.state.ReplayState
import com.smartclicker.app.notifications.NotificationHelper
import com.smartclicker.app.overlay.FloatingWindowManager
import com.smartclicker.app.overlay.OverlayActions
import com.smartclicker.app.recording.GestureRecorder
import com.smartclicker.app.recording.ReplayEngine
import com.smartclicker.app.shizuku.LiveTouchReader
import com.smartclicker.app.utils.Constants
import com.smartclicker.app.utils.Logger
import com.smartclicker.app.utils.displaySize
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground Service (specialUse, API 34+):
 * - держит плавающую панель, рекордер и движок повтора
 * - startForeground вызывается СРАЗУ в onCreate (требование 5 секунд)
 * - START_STICKY + восстановление состояния из SharedPreferences
 * - Управляется broadcast-действиями (OverlayActions) — работает и из фона,
 *   т.к. сервис уже является foreground
 *
 * Ответственность разделена: этот сервис — оркестратор UI-панели и жизненного
 * цикла; жесты — ReplayEngine; события — GestureRecorder; метаданные UI —
 * SmartClickerAccessibilityService.
 */
@AndroidEntryPoint
class FloatingOverlayService : Service() {

    companion object {
        private const val KEY_COUNTER = "record_counter"
        const val ACTION_STOP_EVERYTHING = "com.smartclicker.app.action.STOP_EVERYTHING"

        /** Единственный легальный способ старта из Activity (Android 12+) */
        fun start(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, FloatingOverlayService::class.java).setAction(ACTION_STOP_EVERYTHING))
        }
    }

    @Inject lateinit var recorder: GestureRecorder
    @Inject lateinit var replayEngine: ReplayEngine
    @Inject lateinit var repository: ScriptRepository
    @Inject lateinit var notificationHelper: NotificationHelper

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var overlay: FloatingWindowManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var controlReceiver: BroadcastReceiver? = null
    private var scripts: List<Script> = emptyList()
    private var selectedId = -1L

    // ---- Lifecycle ----

    override fun onCreate() {
        super.onCreate()
        // Обязательно сразу: startForeground в пределах 5 секунд от запуска
        notificationHelper.ensureChannel()
        startForeground(Constants.NOTIFICATION_ID, notificationHelper.buildForegroundNotification())
        Logger.i(Constants.TAG, "FloatingOverlayService onCreate")

        // WakeLock на время возможного повтора — стабильность replay
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smartclicker:replay").apply {
            setReferenceCounted(false)
        }

        overlay = FloatingWindowManager(applicationContext) { event ->
            recorder.onTouchEvent(event)
        }
        if (Settings.canDrawOverlays(this)) {
            overlay?.show()
        } else {
            Logger.e(Constants.TAG, "Overlay permission missing at service start")
            notificationHelper.showErrorNotification(
                getString(com.smartclicker.app.R.string.error_overlay_not_granted),
                getString(com.smartclicker.app.R.string.open_settings)
            )
        }

        registerControlReceiver()
        startStateCollectors()
        restoreState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_EVERYTHING) {
            serviceScope.launch {
                replayEngine.stop()
                touchReader.stop()
                recorder.stop()
                AppState.setRecording(RecordingState.Idle)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        // Повтор, запущенный из приложения (receiver ещё может быть не зарегистрирован)
        if (intent?.action == OverlayActions.ACTION_START_REPLAY) {
            handleAction(intent.action, intent.getLongExtra(OverlayActions.EXTRA_SCRIPT_ID, -1L))
        }
        // Разрешение могли выдать уже после старта сервиса
        if (overlay?.isShown() != true && Settings.canDrawOverlays(this)) overlay?.show()
        return START_STICKY // перезапуск при убийстве системой
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged(newConfig) // поворот экрана
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Logger.w(Constants.TAG, "onLowMemory: recorder buffer=${recorder.isRecording()}")
    }

    override fun onDestroy() {
        Logger.i(Constants.TAG, "FloatingOverlayService onDestroy")
        controlReceiver?.let { runCatching { unregisterReceiver(it) } }
        controlReceiver = null
        runCatching { wakeLock?.release() }
        wakeLock = null
        overlay?.remove() // утечка WindowManager исключена
        overlay = null
        serviceScope.cancel() // утечка корутин исключена
        super.onDestroy()
    }

    // ---- Broadcast control ----

    private fun registerControlReceiver() {
        val filter = IntentFilter().apply {
            addAction(OverlayActions.ACTION_START_RECORDING)
            addAction(OverlayActions.ACTION_PLAY_SELECTED)
            addAction(OverlayActions.ACTION_NEXT_SCRIPT)
            addAction(OverlayActions.ACTION_PAUSE_RECORDING)
            addAction(OverlayActions.ACTION_RESUME_RECORDING)
            addAction(OverlayActions.ACTION_STOP_RECORDING)
            addAction(OverlayActions.ACTION_DISCARD_RECORDING)
            addAction(OverlayActions.ACTION_START_REPLAY)
            addAction(OverlayActions.ACTION_PAUSE_REPLAY)
            addAction(OverlayActions.ACTION_RESUME_REPLAY)
            addAction(OverlayActions.ACTION_STOP_REPLAY)
            addAction(ACTION_STOP_EVERYTHING)
        }
        controlReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                handleAction(intent.action, intent.getLongExtra(OverlayActions.EXTRA_SCRIPT_ID, -1L))
            }
        }
        // Динамическая регистрация: экспорт не нужен
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(controlReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(controlReceiver, filter)
        }
    }

    private fun handleAction(action: String?, scriptId: Long) {
        when (action) {
            OverlayActions.ACTION_START_RECORDING -> startRecording()
            OverlayActions.ACTION_PLAY_SELECTED ->
                if (selectedId >= 0) startReplay(selectedId) else toast(R.string.no_records)
            OverlayActions.ACTION_NEXT_SCRIPT -> if (scripts.isNotEmpty()) {
                val next = (scripts.indexOfFirst { it.id == selectedId } + 1) % scripts.size
                select(scripts[next].id)
            }
            OverlayActions.ACTION_PAUSE_RECORDING -> {
                recorder.pause()
                AppState.setRecording(
                    (AppState.recordingState.value as? RecordingState.Recording)?.let {
                        RecordingState.Paused(it.startedAtMs, System.currentTimeMillis())
                    } ?: AppState.recordingState.value
                )
                overlay?.applyState(FloatingWindowManager.PanelState.RECORDING_PAUSED)
            }
            OverlayActions.ACTION_RESUME_RECORDING -> {
                recorder.resume()
                (AppState.recordingState.value as? RecordingState.Paused)?.let {
                    AppState.setRecording(RecordingState.Recording(it.startedAtMs))
                }
                overlay?.applyState(FloatingWindowManager.PanelState.RECORDING)
            }
            OverlayActions.ACTION_STOP_RECORDING -> stopRecording(save = true)
            OverlayActions.ACTION_DISCARD_RECORDING -> stopRecording(save = false)
            OverlayActions.ACTION_START_REPLAY -> startReplay(scriptId)
            OverlayActions.ACTION_PAUSE_REPLAY -> {
                replayEngine.pause()
                overlay?.applyState(FloatingWindowManager.PanelState.REPLAY_PAUSED)
            }
            OverlayActions.ACTION_RESUME_REPLAY -> {
                replayEngine.resume()
                overlay?.applyState(FloatingWindowManager.PanelState.REPLAYING)
            }
            OverlayActions.ACTION_STOP_REPLAY -> serviceScope.launch {
                replayEngine.stop()
                runCatching { wakeLock?.release() }
                overlay?.applyState(FloatingWindowManager.PanelState.IDLE)
            }
            ACTION_STOP_EVERYTHING -> serviceScope.launch {
                replayEngine.stop()
                recorder.stop()
                AppState.setRecording(RecordingState.Idle)
                stopSelf()
            }
        }
    }

    // ---- Recording ----

    private fun startRecording() {
        if (recorder.isRecording()) return
        if (!SmartClickerAccessibilityService.isServiceEnabled()) {
            Logger.e(Constants.TAG, "Cannot record: accessibility service disabled")
            toast(R.string.error_service_not_enabled)
            return
        }
        replayEngine.let { if (it.isRunning) return }
        // Shizuku запущен и разрешён -> читаем сенсор и не перекрываем экран
        overlay?.liveRecording = touchReader.start()
        val size = displaySize()
        val density = resources.displayMetrics.densityDpi
        recorder.start(size.x, size.y, density, object : GestureRecorder.Listener {
            override fun onLongRecordingWarning() {
                notificationHelper.showErrorNotification(
                    getString(com.smartclicker.app.R.string.recording_warning_long), ""
                )
            }
            override fun onAutoStop() {
                serviceScope.launch { stopRecording(save = true) }
                notificationHelper.showErrorNotification(
                    getString(com.smartclicker.app.R.string.recording_stopped_limit), ""
                )
            }
        })
        AppState.setRecording(RecordingState.Recording(System.currentTimeMillis()))
        AppState.setRecordingSeconds(0)
        overlay?.applyState(FloatingWindowManager.PanelState.RECORDING)
        Logger.i(Constants.TAG, "Recording started")
        if (overlay?.liveRecording == true) watchShizuku()    }

    /** Shizuku не ответил -> честно переходим на обычную запись, а не пишем пустоту */
    private fun watchShizuku() = serviceScope.launch {
        delay(2500)
        if (recorder.isRecording() && overlay?.liveRecording == true && !touchReader.ready) {
            touchReader.stop()
            overlay?.liveRecording = false
            overlay?.applyState(FloatingWindowManager.PanelState.RECORDING)
            toast(R.string.shizuku_failed)
        }
    }

    /** ⏹ сразу сохраняет запись под именем «Запись #N»: из игры выходить не нужно */
    private fun stopRecording(save: Boolean) {
        touchReader.stop() // сначала отпускаем прижатые пальцы
        val script = recorder.stop()
        AppState.setRecording(RecordingState.Idle)
        AppState.setRecordingSeconds(0)
        overlay?.applyState(FloatingWindowManager.PanelState.IDLE)
        if (save) {
            if (script == null) {
                toast(R.string.nothing_recorded)
            } else serviceScope.launch {
                val prefs = getSharedPreferences(Constants.STATE_PREFS, Context.MODE_PRIVATE)
                val number = prefs.getInt(KEY_COUNTER, 0) + 1
                prefs.edit().putInt(KEY_COUNTER, number).apply()
                val name = getString(R.string.record_name, number)
                selectedId = repository.saveScript(
                    name, null, script, emptyList(), 500, 0, ScaleMode.EXACT
                )
                overlay?.setSelected(name)
                Toast.makeText(
                    this@FloatingOverlayService, getString(R.string.saved_as, name), Toast.LENGTH_SHORT
                ).show()
            }
        }
        Logger.i(Constants.TAG, "Recording stopped, save=$save")
    }

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun select(id: Long) {
        selectedId = id
        overlay?.setSelected(scripts.firstOrNull { it.id == id }?.name)
    }

    private val touchReader by lazy {
        LiveTouchReader(
            this,
            isPanel = { x, y -> overlay?.panelContains(x, y) == true },
            onTouch = { type, id, x, y, time -> recorder.onRawTouch(type, id, x, y, time) }
        )
    }

    // ---- Replay ----

    private fun startReplay(scriptId: Long) {
        if (!SmartClickerAccessibilityService.isServiceEnabled()) {
            Logger.e(Constants.TAG, "Cannot replay: accessibility service disabled")
            notificationHelper.showErrorNotification(
                getString(com.smartclicker.app.R.string.error_service_not_enabled), ""
            )
            return
        }
        serviceScope.launch {
            val entity = repository.getScript(scriptId) ?: run {
                Logger.e(Constants.TAG, "Script $scriptId not found")
                return@launch
            }
            val recorded = repository.getRecordedScript(scriptId) ?: run {
                Logger.e(Constants.TAG, "Script $scriptId JSON missing or corrupted")
                return@launch
            }
            runCatching { wakeLock?.acquire(10 * 60 * 60 * 1000L) } // до 10ч
            replayEngine.stop()
            replayEngine.start(
                script = recorded,
                scriptId = entity.id,
                scriptName = entity.name,
                loopDelayMs = entity.loopDelayMs,
                jitterPx = entity.jitterPx,
                scaleMode = entity.scaleMode,
                screenSize = { displaySize() },
                listener = object : ReplayEngine.Listener {
                    override fun onError(message: String) {
                        notificationHelper.showErrorNotification(
                            getString(com.smartclicker.app.R.string.replay_error), message
                        )
                    }
                },
                onInjecting = { injecting -> overlay?.setTouchable(!injecting) }
            )
            overlay?.applyState(FloatingWindowManager.PanelState.REPLAYING)
        }
    }

    // ---- State: collectors & persistence ----

    private fun startStateCollectors() {
        // Список записей для кнопок ▶ и ⇄ на панели (новые первыми)
        serviceScope.launch {
            repository.observeScripts().collectLatest { list ->
                scripts = list.sortedByDescending { it.createdAt }
                select(scripts.firstOrNull { it.id == selectedId }?.id ?: scripts.firstOrNull()?.id ?: -1L)
            }
        }
        // Таймер записи
        serviceScope.launch {
            while (isActive) {
                val st = AppState.recordingState.value
                if (st is RecordingState.Recording) {
                    AppState.setRecordingSeconds(System.currentTimeMillis() - st.startedAtMs)
                }
                delay(500)
            }
        }
        // Обновление панели: таймер записи
        serviceScope.launch {
            AppState.recordingSeconds.collectLatest { ms ->
                overlay?.updateRecordingTime(ms)
            }
        }
        // Обновление панели: итерации повтора
        serviceScope.launch {
            AppState.replayIteration.collectLatest { iteration ->
                val st = AppState.replayState.value
                val name = when (st) {
                    is ReplayState.Running -> st.scriptName
                    is ReplayState.Paused -> st.scriptName
                    else -> ""
                }
                if (name.isNotEmpty()) overlay?.updateReplayInfo(name, iteration)
            }
        }
        // Пауза при выключении экрана во время replay
        serviceScope.launch {
            var wasRunning = false
            while (isActive) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val screenOn = pm.isInteractive
                val replaying = AppState.replayState.value is ReplayState.Running
                if (!screenOn && replaying) {
                    wasRunning = true
                    replayEngine.pause()
                    overlay?.applyState(FloatingWindowManager.PanelState.REPLAY_PAUSED)
                    Logger.i(Constants.TAG, "Screen off — replay paused")
                } else if (screenOn && wasRunning) {
                    wasRunning = false
                }
                delay(1000)
            }
        }
    }

    private fun restoreState() {
        // Восстановление после перезапуска процесса
        getSharedPreferences(Constants.STATE_PREFS, Context.MODE_PRIVATE).apply {
            // Состояние «запись/повтор» не восстанавливаем по событиюм — только панель.
            // Запись без активной сессии теряет смысл, поэтому IDLE.
            AppState.setRecording(RecordingState.Idle)
            AppState.setReplay(ReplayState.Idle)
        }
    }
}
