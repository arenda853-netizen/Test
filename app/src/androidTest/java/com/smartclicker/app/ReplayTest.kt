package com.smartclicker.app

import android.app.UiAutomation
import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smartclicker.app.domain.model.*
import com.smartclicker.app.domain.usecase.*
import com.smartclicker.app.overlay.FloatingWindowManager
import com.smartclicker.app.recording.GestureRecorder
import com.smartclicker.app.recording.ReplayEngine
import com.smartclicker.app.service.SmartClickerAccessibilityService
import com.smartclicker.app.utils.displaySize
import android.content.pm.ActivityInfo
import java.util.Collections
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Проверяет на эмуляторе, какие касания реально получает экран при повторе */
@RunWith(AndroidJUnit4::class)
class ReplayTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instr.targetContext
    private val automation get() =
        instr.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    private data class Seen(val action: Int, val pointers: Int, val x: Float, val y: Float)
    private val seen = Collections.synchronizedList(mutableListOf<Seen>())

    private fun shell(cmd: String) {
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(cmd)).use { it.readBytes() }
    }

    @Before
    fun setUp() {
        automation
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        shell("settings put secure enabled_accessibility_services " +
            "${context.packageName}/${SmartClickerAccessibilityService::class.java.name}")
        shell("settings put secure accessibility_enabled 1")
        repeat(100) { if (SmartClickerAccessibilityService.instance == null) Thread.sleep(100) }
        assertNotNull("служба не подключилась", SmartClickerAccessibilityService.instance)
    }

    private fun withProbe(block: (ActivityScenario<MainActivity>) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val view = View(activity)
                view.setOnTouchListener { _, e ->
                    val dx = e.rawX - e.x
                    val dy = e.rawY - e.y
                    seen.add(Seen(e.actionMasked, e.pointerCount, e.x + dx, e.y + dy))
                    true
                }
                activity.setContentView(view)
            }
            Thread.sleep(1500)
            block(scenario)
        }
    }

    private fun replay(script: RecordedScript, waitMs: Long) {
        val engine = ReplayEngine(ValidateCoordinatesUseCase())
        seen.clear()
        engine.start(script, 1, "test", 20_000, 0, ScaleMode.EXACT,
            { context.displaySize() },
            object : ReplayEngine.Listener { override fun onError(message: String) = fail(message) })
        Thread.sleep(waitMs)
        runBlocking { engine.stop() }
        Log.i("ReplayTest", "seen=" + seen.size + " " + seen.take(60))
    }

    private fun event(type: GestureType, id: Int, x: Float, y: Float, t: Long) =
        GestureEvent(type, id, x, y, 1f, 1f, t)

    private fun script(events: List<GestureEvent>): RecordedScript {
        val m = context.resources.displayMetrics
        return RecordedScript(m.widthPixels, m.heightPixels, m.densityDpi, events, 0, events.last().timeMs)
    }

    private fun assertContinuous(minMoves: Int, minSpanX: Float) {
        val list = seen.toList()
        assertEquals("должен быть один DOWN: $list", 1, list.count { it.action == MotionEvent.ACTION_DOWN })
        assertEquals("должен быть один UP: $list", 1, list.count { it.action == MotionEvent.ACTION_UP })
        val moves = list.count { it.action == MotionEvent.ACTION_MOVE }
        assertTrue("мало MOVE: $moves из ${list.size}", moves >= minMoves)
        val span = list.maxOf { it.x } - list.minOf { it.x }
        assertTrue("движение слишком короткое: $span", span >= minSpanX)
    }

    @Test
    fun tapIsReplayed() = withProbe {
        replay(script(listOf(
            event(GestureType.DOWN, 0, 500f, 900f, 0),
            event(GestureType.UP, 0, 500f, 900f, 80))), 2500)
        assertEquals(1, seen.count { it.action == MotionEvent.ACTION_DOWN })
        assertEquals(1, seen.count { it.action == MotionEvent.ACTION_UP })
    }

    @Test
    fun circleIsOneContinuousGesture() = withProbe {
        val points = (0..40).map {
            val a = it * 2 * Math.PI / 40
            (540 + 200 * cos(a)).toFloat() to (1000 + 200 * sin(a)).toFloat()
        }
        val events = points.mapIndexed { i, (x, y) ->
            val type = when (i) { 0 -> GestureType.DOWN; points.lastIndex -> GestureType.UP; else -> GestureType.MOVE }
            event(type, 0, x, y, i * 30L)
        }
        replay(script(events), 3500)
        assertContinuous(minMoves = 20, minSpanX = 350f)
    }

    @Test
    fun twoFingersShareOneGesture() = withProbe {
        replay(script(listOf(
            event(GestureType.DOWN, 0, 300f, 800f, 0),
            event(GestureType.POINTER_DOWN, 1, 700f, 1200f, 100),
            event(GestureType.MOVE, 0, 500f, 800f, 500),
            event(GestureType.MOVE, 1, 500f, 1200f, 500),
            event(GestureType.POINTER_UP, 1, 500f, 1200f, 700),
            event(GestureType.UP, 0, 500f, 800f, 900))), 3500)
        assertTrue("второй палец не появился: $seen", seen.any { it.pointers == 2 })
    }

    /** Старт повтора в вертикальном положении, «игра» потом уходит в горизонтальное */
    @Test
    fun landscapeScriptStartedInPortraitKeepsItsShape() = withProbe { scenario ->
        val size = context.displaySize()
        val w = maxOf(size.x, size.y)
        val h = minOf(size.x, size.y)
        val xs = listOf(w - 700f, w - 550f, w - 400f, w - 300f)
        val events = xs.mapIndexed { i, x ->
            val type = when (i) { 0 -> GestureType.DOWN; xs.lastIndex -> GestureType.UP; else -> GestureType.MOVE }
            event(type, 0, x, h / 2f, i * 200L)
        }
        val script = RecordedScript(w, h, 440, events, 0, 600)
        val engine = ReplayEngine(ValidateCoordinatesUseCase())
        seen.clear()
        engine.start(script, 1, "test", 20_000, 0, ScaleMode.EXACT, { context.displaySize() },
            object : ReplayEngine.Listener { override fun onError(message: String) = fail(message) })
        Thread.sleep(2000)
        assertTrue("жест ушёл в вертикальный экран: $seen", seen.isEmpty())
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        // Activity пересоздаётся при повороте, поэтому проба ставится заново
        Thread.sleep(200)
        scenario.onActivity { activity ->
            val view = View(activity)
            view.setOnTouchListener { _, e ->
                seen.add(Seen(e.actionMasked, e.pointerCount, e.rawX, e.rawY))
                true
            }
            activity.setContentView(view)
        }
        Thread.sleep(4000)
        runBlocking { engine.stop() }
        assertContinuous(minMoves = 10, minSpanX = 350f)
    }

    /** Полный путь: свайп пальцем -> запись через оверлей -> повтор */
    @Test
    fun recordedSwipeReplaysAsSwipe() = withProbe {
        val recorder = GestureRecorder(NormalizeEventsUseCase(), CalculateDurationUseCase())
        val m = context.resources.displayMetrics
        lateinit var overlay: FloatingWindowManager
        instr.runOnMainSync {
            overlay = FloatingWindowManager(context) { recorder.onTouchEvent(it) }
            overlay.show()
            recorder.start(m.widthPixels, m.heightPixels, m.densityDpi, object : GestureRecorder.Listener {
                override fun onLongRecordingWarning() {}
                override fun onAutoStop() {}
            })
            overlay.applyState(FloatingWindowManager.PanelState.RECORDING)
        }
        Thread.sleep(1000)
        shell("input swipe 200 900 800 900 800")
        Thread.sleep(2500)
        val recorded = recorder.stop()
        instr.runOnMainSync { overlay.remove() }
        Thread.sleep(500)
        assertNotNull("ничего не записано", recorded)
        Log.i("ReplayTest", "recorded=" + recorded!!.events.size + " " + recorded.events.take(30))
        assertTrue("в записи нет MOVE: ${recorded.events}",
            recorded.events.count { it.type == GestureType.MOVE } >= 5)
        replay(recorded, 3000)
        assertContinuous(minMoves = 10, minSpanX = 450f)
    }
}
