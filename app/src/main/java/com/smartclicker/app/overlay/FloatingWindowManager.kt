package com.smartclicker.app.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.setPadding
import com.smartclicker.app.MainActivity
import com.smartclicker.app.R
import com.smartclicker.app.service.SmartClickerAccessibilityService
import com.smartclicker.app.domain.state.AppState
import com.smartclicker.app.domain.state.RecordingState
import com.smartclicker.app.domain.state.ReplayState
import com.smartclicker.app.utils.Constants
import com.smartclicker.app.utils.Logger
import com.smartclicker.app.utils.statusBarHeight
import com.smartclicker.app.utils.windowManager
import kotlin.math.abs

/**
 * Плавающая панель, построенная кодом (View-based, Compose в WindowManager нестабилен).
 * - Draggable + snap к ближайшему боковому краю
 * - Сворачивание в круглую иконку 56dp
 * - Состояния: IDLE / RECORDING / PAUSED / REPLAYING + готовность к сохранению
 * - В режиме записи панель touchable и перехватывает касания (GestureRecorder)
 * - Во всех прочих режимах touch отключается, чтобы не «съедать» чужие касания
 */
class FloatingWindowManager(
    private val context: Context,
    private val onRecordingTouch: (MotionEvent) -> Boolean
) {
    enum class PanelState { IDLE, RECORDING, RECORDING_PAUSED, READY_TO_SAVE, REPLAYING, REPLAY_PAUSED }

    private var windowManager: WindowManager = context.windowManager()
    private var container: LinearLayout? = null
    private var state = PanelState.IDLE
    private var collapsed = false
    private var btnNext: TextView? = null
    private var btnApp: TextView? = null
    private var selectedName: String? = null

    // Позиция и drag
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var startDragX = 0f
    private var startDragY = 0f
    private var dragging = false
    private var panelX = 0
    private var panelY = 200

    // View-элементы
    private var statusDot: View? = null
    private var titleView: TextView? = null
    private var subtitleView: TextView? = null
    private var btnLeft: TextView? = null
    private var btnRight: TextView? = null
    private var expandedContent: LinearLayout? = null

    fun isShown(): Boolean = container?.parent != null

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (!Settings.canDrawOverlays(context)) {
            Logger.e(com.smartclicker.app.utils.Constants.TAG, "Overlay permission missing, cannot show panel")
            return
        }
        // Двойное добавление исключено: удаляем старый вью перед новым
        removeInternal()
        val sizeDp = 56
        val density = context.resources.displayMetrics.density
        val sizePx = (sizeDp * density).toInt()

        container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = panelBackground()
            setPadding((8 * density).toInt())
            elevation = 8f
        }
        expandedContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        statusDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx / 3, sizePx / 3).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginEnd = (6 * density).toInt()
            }
            background = circleDrawable(Color.GRAY)
        }
        titleView = TextView(context).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            text = context.getString(R.string.status_idle)
        }
        subtitleView = TextView(context).apply {
            textSize = 11f
            setTextColor(Color.LTGRAY)
            text = ""
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(subtitleView)
        }
        btnLeft = buttonView("⏸")
        btnRight = buttonView("⏹")
        btnNext = buttonView("⇄").apply {
            setOnClickListener { OverlayActions.broadcast(context, OverlayActions.ACTION_NEXT_SCRIPT) }
        }
        btnApp = buttonView("☰").apply { setOnClickListener { openApp() } }

        container!!.addView(statusDot)
        expandedContent!!.addView(texts)
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnLeft)
            addView(btnRight)
            addView(btnNext)
            addView(btnApp)
        }
        expandedContent!!.addView(buttons)
        container!!.addView(expandedContent)

        // Перетаскивание панели; тап по индикатору сворачивает/разворачивает
        container!!.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.rawX; lastTouchY = event.rawY
                    startDragX = event.rawX; startDragY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastTouchX
                    val dy = event.rawY - lastTouchY
                    if (!dragging && (abs(event.rawX - startDragX) > 24 || abs(event.rawY - startDragY) > 24)) {
                        dragging = true
                    }
                    if (dragging) {
                        panelX += dx.toInt(); panelY += dy.toInt()
                        updatePosition()
                    }
                    lastTouchX = event.rawX; lastTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) setCollapsed(!collapsed) else snapToEdge()
                    true
                }
                else -> false
            }
        }

        val params = buildParams(sizePx)
        try {
            windowManager.addView(container, params)
            setCollapsed(false)
            applyState(PanelState.IDLE)
            Logger.i(com.smartclicker.app.utils.Constants.TAG, "Overlay panel shown")
        } catch (t: Throwable) {
            // BadTokenException / SecurityException — разрешение отозвали на лету
            Logger.e(com.smartclicker.app.utils.Constants.TAG, "addView failed", t)
            container = null
        }
    }

    private fun buildParams(sizePx: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = panelX
            y = maxOf(panelY, context.statusBarHeight())
        }
    }

    // ---- Слой записи: прозрачное окно на весь экран под панелью ----

    private var capture: View? = null
    var liveRecording = false

    fun panelContains(x: Int, y: Int): Boolean {
        val c = container ?: return false
        val location = IntArray(2)
        c.getLocationOnScreen(location)
        return x >= location[0] && x < location[0] + c.width &&
            y >= location[1] && y < location[1] + c.height
    }
    private val handler = Handler(Looper.getMainLooper())
    private val strokes = LinkedHashMap<Int, Path>()
    private val finished = mutableListOf<Path>()
    private var downTime = 0L

    private fun captureParams(touchable: Boolean) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        // Android 12+ пропускает касания сквозь оверлей только при alpha <= 0.8
        alpha = 0.7f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun setCaptureTouchable(touchable: Boolean) {
        val v = capture ?: return
        runCatching { windowManager.updateViewLayout(v, captureParams(touchable)) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showCapture() {
        // С Shizuku экран не перекрываем: касания читаются прямо с сенсора
        if (liveRecording || capture != null) return
        val view = View(context)
        view.setOnTouchListener { _, event ->
            if (state == PanelState.RECORDING) {
                // Переводим в экранные координаты (включая historical-точки)
                val screen = MotionEvent.obtain(event)
                screen.offsetLocation(event.rawX - event.x, event.rawY - event.y)
                onRecordingTouch(screen)
                val forward = context.getSharedPreferences(Constants.STATE_PREFS, Context.MODE_PRIVATE)
                    .getBoolean(Constants.KEY_FORWARD, false)
                if (forward) collect(screen)
                screen.recycle()
            }
            true
        }
        runCatching {
            windowManager.addView(view, captureParams(true))
            capture = view
            // Панель поднимаем поверх слоя записи
            container?.let {
                val p = it.layoutParams
                windowManager.removeViewImmediate(it)
                windowManager.addView(it, p)
            }
        }.onFailure { Logger.e(com.smartclicker.app.utils.Constants.TAG, "capture failed", it) }
    }

    private fun hideCapture() {
        capture?.let { runCatching { windowManager.removeView(it) } }
        capture = null
        strokes.clear()
        finished.clear()
    }

    /** Копит жест, чтобы после отпускания передать его приложению под оверлеем */
    private fun collect(e: MotionEvent) {
        val index = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    strokes.clear(); finished.clear(); downTime = e.eventTime
                }
                strokes[e.getPointerId(index)] = Path().apply {
                    val x = e.getX(index).coerceAtLeast(0f)
                    val y = e.getY(index).coerceAtLeast(0f)
                    moveTo(x, y); lineTo(x + 0.5f, y + 0.5f)
                }
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                strokes[e.getPointerId(i)]?.lineTo(e.getX(i).coerceAtLeast(0f), e.getY(i).coerceAtLeast(0f))
            }
            MotionEvent.ACTION_POINTER_UP -> strokes.remove(e.getPointerId(index))?.let { finished.add(it) }
            MotionEvent.ACTION_UP -> {
                finished.addAll(strokes.values)
                strokes.clear()
                passThrough(finished.toList(), (e.eventTime - downTime).coerceIn(50L, 30_000L))
            }
            MotionEvent.ACTION_CANCEL -> { strokes.clear(); finished.clear() }
        }
    }

    private fun passThrough(paths: List<Path>, duration: Long) {
        val service = SmartClickerAccessibilityService.instance ?: return
        if (paths.isEmpty()) return
        val builder = GestureDescription.Builder()
        paths.take(10).forEach { builder.addStroke(GestureDescription.StrokeDescription(it, 0, duration)) }
        setCaptureTouchable(false)
        val restore = Runnable { setCaptureTouchable(true) }
        handler.postDelayed({
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { restore.run() }
                override fun onCancelled(g: GestureDescription?) { restore.run() }
            }
            if (!service.dispatchGesture(builder.build(), callback, handler)) restore.run()
        }, 100)
    }

    /** false = FLAG_NOT_TOUCHABLE: панель не перехватывает инжектируемый жест */
    fun setTouchable(touchable: Boolean) {
        val c = container ?: return
        val params = c.layoutParams as WindowManager.LayoutParams
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        // Android 12+ пропускает касания сквозь оверлей только при alpha <= 0.8
        params.alpha = if (touchable) 1f else 0.7f
        runCatching { windowManager.updateViewLayout(c, params) }
    }

    fun applyState(newState: PanelState) {
        state = newState
        if (newState == PanelState.RECORDING) { showCapture(); setCaptureTouchable(true) }
        else if (newState != PanelState.RECORDING_PAUSED) hideCapture()
        else setCaptureTouchable(false) // на паузе касания идут прямо в приложение
        if (container == null) return
        val idle = if (newState == PanelState.IDLE) View.VISIBLE else View.GONE
        btnNext?.visibility = idle
        btnApp?.visibility = idle
        when (newState) {
            PanelState.IDLE -> {
                statusDot?.background = circleDrawable(Color.GRAY)
                titleView?.text = context.getString(R.string.status_idle)
                subtitleView?.text = selectedName ?: context.getString(R.string.no_records)
                btnLeft?.text = "●"
                btnRight?.text = "▶"
                btnLeft?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_START_RECORDING)
                }
                btnRight?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_PLAY_SELECTED)
                }
                setCollapsed(collapsed)
            }
            PanelState.RECORDING -> {
                statusDot?.background = circleDrawable(Color.RED)
                titleView?.text = context.getString(R.string.overlay_recording)
                subtitleView?.text = "00:00"
                btnLeft?.text = "⏸"
                btnRight?.text = "⏹"
                btnLeft?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_PAUSE_RECORDING)
                }
                btnRight?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_STOP_RECORDING)
                }
                setCollapsed(false)
            }
            PanelState.RECORDING_PAUSED -> {
                statusDot?.background = circleDrawable(Color.YELLOW)
                titleView?.text = context.getString(R.string.overlay_paused)
                btnLeft?.text = "▶"
                btnRight?.text = "⏹"
                btnLeft?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_RESUME_RECORDING)
                }
                btnRight?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_STOP_RECORDING)
                }
            }
            PanelState.READY_TO_SAVE -> {
                statusDot?.background = circleDrawable(Color.GREEN)
                titleView?.text = context.getString(R.string.overlay_ready)
                subtitleView?.text = ""
                btnLeft?.text = "💾"
                btnRight?.text = "🗑"
                btnLeft?.setOnClickListener { openApp() }
                btnRight?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_DISCARD_RECORDING)
                }
                setCollapsed(false)
            }
            PanelState.REPLAYING -> {
                statusDot?.background = circleDrawable(Color.GREEN)
                titleView?.text = context.getString(R.string.overlay_replaying)
                subtitleView?.text = "…"
                btnLeft?.text = "⏸"
                btnRight?.text = "⏹"
                btnLeft?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_PAUSE_REPLAY)
                }
                btnRight?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_STOP_REPLAY)
                }
                setCollapsed(false)
            }
            PanelState.REPLAY_PAUSED -> {
                statusDot?.background = circleDrawable(Color.YELLOW)
                titleView?.text = context.getString(R.string.overlay_paused)
                btnLeft?.text = "▶"
                btnRight?.text = "⏹"
                btnLeft?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_RESUME_REPLAY)
                }
                btnRight?.setOnClickListener {
                    OverlayActions.broadcast(context, OverlayActions.ACTION_STOP_REPLAY)
                }
            }
        }
    }

    /** Название записи, которую запустит ▶ */
    fun setSelected(name: String?) {
        selectedName = name
        if (state == PanelState.IDLE) {
            subtitleView?.text = name ?: context.getString(R.string.no_records)
        }
    }

    fun updateRecordingTime(ms: Long) {
        if (state == PanelState.RECORDING || state == PanelState.RECORDING_PAUSED) {
            subtitleView?.text = ms.formatTimeShort()
        }
    }

    fun updateReplayInfo(scriptName: String, iteration: Int) {
        if (state == PanelState.REPLAYING || state == PanelState.REPLAY_PAUSED) {
            titleView?.text = context.getString(R.string.overlay_replaying)
            subtitleView?.text = "$scriptName · ${context.getString(R.string.iteration_label)} $iteration"
        }
    }

    fun setCollapsed(collapsed: Boolean) {
        this.collapsed = collapsed
        val c = container ?: return
        expandedContent?.visibility = if (collapsed) View.GONE else View.VISIBLE
        try { windowManager.updateViewLayout(c, c.layoutParams) } catch (_: Throwable) {}
    }

    /** Snap к ближайшему боковому краю */
    private fun snapToEdge() {
        val c = container ?: return
        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels
        val half = c.width / 2
        val targetX = if (panelX + half < screenW / 2) 0 else screenW - c.width
        // Простая анимация — интерполяция за 150мс
        val startX = panelX
        val delta = targetX - startX
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 150
            addUpdateListener { panelX = startX + (delta * it.animatedValue as Float).toInt(); updatePosition() }
            start()
        }
    }

    private fun updatePosition() {
        val c = container ?: return
        val params = c.layoutParams as WindowManager.LayoutParams
        params.x = panelX
        params.y = maxOf(panelY, context.statusBarHeight())
        try { windowManager.updateViewLayout(c, params) } catch (_: Throwable) {}
    }

    /** Пересчёт при повороте экрана */
    fun onConfigurationChanged(newConfig: Configuration) {
        val dm = context.resources.displayMetrics
        panelX = panelX.coerceIn(0, dm.widthPixels)
        panelY = panelY.coerceIn(context.statusBarHeight(), dm.heightPixels)
        updatePosition()
    }

    private fun openApp() {
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun remove() {
        hideCapture()
        removeInternal()
        Logger.i(com.smartclicker.app.utils.Constants.TAG, "Overlay panel removed")
    }

    private fun removeInternal() {
        container?.let {
            try { windowManager.removeView(it) } catch (t: Throwable) {
                Logger.e(com.smartclicker.app.utils.Constants.TAG, "removeView failed", t)
            }
        }
        container = null
    }

    // ---- view-строители ----
    private fun panelBackground() = GradientDrawable().apply {
        cornerRadius = 28f
        setColor(0xCC263238.toInt())
        setStroke(2, 0x66FFFFFF)
    }

    private fun circleDrawable(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun buttonView(label: String) = TextView(context).apply {
        text = label
        textSize = 16f
        setTextColor(Color.WHITE)
        setPadding(24, 12, 24, 12)
        minWidth = (48 * context.resources.displayMetrics.density).toInt()
        minHeight = (48 * context.resources.displayMetrics.density).toInt()
        gravity = Gravity.CENTER
    }

    private fun Long.formatTimeShort(): String {
        val s = this / 1000
        return "%02d:%02d".format(s / 60, s % 60)
    }
}
