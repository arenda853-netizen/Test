package com.smartclicker.app

import android.app.UiAutomation
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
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
import com.smartclicker.app.shizuku.LiveTouchReader
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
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

    /** Палец 1 держит и двигает «джойстик», палец 2 в это время жмёт кнопку 15 раз */
    private fun joystickWithTaps(): List<GestureEvent> {
        val list = mutableListOf(event(GestureType.DOWN, 0, 250f, 1400f, 0))
        for (t in 20L..6000L step 20) {
            // первую секунду стик удерживается на месте
            val x = if (t <= 1000) 250f else 250f + 150f * sin((t - 1000) / 400.0).toFloat()
            list.add(event(GestureType.MOVE, 0, x, 1400f, t))
        }
        list.add(event(GestureType.UP, 0, list.last().x, 1400f, 6010))
        for (i in 0 until 15) {
            val t = 200L + i * 350
            list.add(event(GestureType.POINTER_DOWN, 1, 800f, 900f, t))
            list.add(event(GestureType.POINTER_UP, 1, 800f, 900f, t + 100))
        }
        return list.sortedBy { it.timeMs }
    }

    @Test
    fun allTapsHappenWhileJoystickIsHeld() = withProbe {
        replay(script(joystickWithTaps()), 11_000)
        val list = seen.toList()
        assertEquals("стик нажат один раз: $list", 1, list.count { it.action == MotionEvent.ACTION_DOWN })
        assertEquals("стик отпущен один раз", 1, list.count { it.action == MotionEvent.ACTION_UP })
        assertEquals("все нажатия вторым пальцем", 15, list.count { it.action == MotionEvent.ACTION_POINTER_DOWN })
        assertEquals(15, list.count { it.action == MotionEvent.ACTION_POINTER_UP })
        assertEquals(0, list.count { it.action == MotionEvent.ACTION_CANCEL })
    }

    @Test
    fun stopReleasesHeldFinger() = withProbe {
        replay(script(joystickWithTaps()), 2500)
        Thread.sleep(500)
        val last = seen.last().action
        assertTrue("палец остался нажат: ${seen.takeLast(5)}",
            last == MotionEvent.ACTION_UP || last == MotionEvent.ACTION_CANCEL)
    }

    /** Запись двух пальцев через оверлей: 8 нажатий подряд во время удержания */
    @Test
    fun recordingKeepsEveryTouch() = withProbe {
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
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, count: Int) {
            val props = Array(count) { i ->
                MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
            }
            val coords = Array(count) { i ->
                MotionEvent.PointerCoords().apply {
                    x = if (i == 0) 250f else 800f
                    y = if (i == 0) 1400f else 900f
                    pressure = 1f; size = 1f
                }
            }
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            assertTrue(automation.injectInputEvent(e, true))
            e.recycle()
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, 1)
        repeat(8) {
            Thread.sleep(60)
            send(MotionEvent.ACTION_POINTER_DOWN or second, 2)
            Thread.sleep(60)
            send(MotionEvent.ACTION_POINTER_UP or second, 2)
        }
        send(MotionEvent.ACTION_UP, 1)
        Thread.sleep(500)
        val recorded = recorder.stop()!!
        instr.runOnMainSync { overlay.remove() }
        assertEquals("записано касаний: ${recorded.events}", 9, recorded.gestureCount)
    }

    /**
     * Настоящий Shizuku и настоящий сенсор эмулятора: палец подаётся через sendevent (ниже Android),
     * приложение на экране обязано получить касания, а запись — увидеть их же.
     */
    @Test
    fun shizukuRecordsWhileScreenStaysUsable() = withProbe {
        if (!LiveTouchReader.isAvailable()) {
            LiveTouchReader.requestPermission()
            val device = UiDevice.getInstance(instr)
            val allow = device.wait(Until.findObject(By.textContains("Allow all the time")), 10_000)
            assertNotNull("нет диалога Shizuku", allow)
            allow.click()
            repeat(50) { if (!LiveTouchReader.isAvailable()) Thread.sleep(100) }
        }
        assertTrue("Shizuku не доступен", LiveTouchReader.isAvailable())
        val recorder = GestureRecorder(NormalizeEventsUseCase(), CalculateDurationUseCase())
        val size = context.displaySize()
        lateinit var overlay: FloatingWindowManager
        lateinit var reader: LiveTouchReader
        instr.runOnMainSync {
            overlay = FloatingWindowManager(context) { recorder.onTouchEvent(it) }
            overlay.show()
            reader = LiveTouchReader(context, { x, y -> overlay.panelContains(x, y) }, recorder::onRawTouch)
            recorder.start(size.x, size.y, 440, object : GestureRecorder.Listener {
                override fun onLongRecordingWarning() {}
                override fun onAutoStop() {}
            })
            overlay.liveRecording = reader.start()
            overlay.applyState(FloatingWindowManager.PanelState.RECORDING)
        }
        Thread.sleep(3000)
        seen.clear()

        val dev = touchDevice
        fun ev(type: Int, code: Int, value: Int) {
            val io = automation.executeShellCommandRwe("sendevent $dev $type $code $value")
            io[1].close()
            val out = ParcelFileDescriptor.AutoCloseInputStream(io[0]).use { String(it.readBytes()) }
            val err = ParcelFileDescriptor.AutoCloseInputStream(io[2]).use { String(it.readBytes()) }
            if ((out + err).isNotBlank()) Log.e("ReplayTest", "sendevent: $out $err")
        }
        Log.i("ReplayTest", "touch device $dev")
        fun frame() = ev(0, 0, 0)
        fun finger(slot: Int, id: Int, x: Int, y: Int) {
            ev(3, 47, slot); ev(3, 57, id); ev(3, 53, x); ev(3, 54, y)
            ev(3, 48, 20); ev(3, 58, 500) // без давления Android считает палец «парящим»
        }
        // первый палец держит стик и двигает его, второй три раза жмёт кнопку
        finger(0, 100, 8000, 20000); ev(1, 330, 1); frame()
        repeat(3) {
            finger(1, 200 + it, 24000, 14000); frame()
            ev(3, 47, 1); ev(3, 57, -1); frame()
            ev(3, 47, 0); ev(3, 53, 9000 + it * 1000); frame()
        }
        ev(3, 47, 0); ev(3, 57, -1); ev(1, 330, 0); frame()
        Thread.sleep(1500)
        val live = seen.toList()
        instr.runOnMainSync { reader.stop() }
        val recorded = recorder.stop()
        instr.runOnMainSync { overlay.remove() }

        Log.i("ReplayTest", "live=$live recorded=${recorded?.events}")
        assertTrue("экран перекрыт, игра не получила касания: $live",
            live.count { it.action == MotionEvent.ACTION_POINTER_DOWN } == 3)
        assertNotNull("Shizuku ничего не записал", recorded)
        assertEquals("записано: ${recorded!!.events}", 4, recorded.gestureCount)
        val first = recorded.events.first()
        assertEquals("X не совпадает с экраном", live.first().x, first.x, 4f)
        assertEquals("Y не совпадает с экраном", live.first().y, first.y, 4f)
    }

    private val touchDevice: String
        get() {
            val dump = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("getevent -pl"))
                .use { String(it.readBytes()) }
            Log.i("ReplayTest", dump.take(3000))
            return dump.split(Regex("(?=add device \\d+:)"))
                .filter { "ABS_MT_POSITION_X" in it && "multi_touch_1\"" in it }
                .map { Regex("add device \\d+: (\\S+)").find(it)!!.groupValues[1] }
                .first()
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
