package com.smartclicker.app

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.smartclicker.app.service.FloatingOverlayService
import com.smartclicker.app.service.SmartClickerAccessibilityService
import com.smartclicker.app.shizuku.LiveTouchReader
import com.smartclicker.app.utils.displaySize
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Как пользователь: нажимаем кнопки плавающей панели настоящими касаниями */
@RunWith(AndroidJUnit4::class)
class PanelTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val context = instr.targetContext

    @Test
    fun recordSaveAndReplayFromPanel() {
        Configurator.getInstance().uiAutomationFlags =
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
        val automation = instr.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(cmd: String): String = ParcelFileDescriptor
            .AutoCloseInputStream(automation.executeShellCommand(cmd)).use { String(it.readBytes()) }
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        shell("settings put secure enabled_accessibility_services " +
            "${context.packageName}/${SmartClickerAccessibilityService::class.java.name}")
        shell("settings put secure accessibility_enabled 1")
        repeat(100) { if (SmartClickerAccessibilityService.instance == null) Thread.sleep(100) }
        assertNotNull(SmartClickerAccessibilityService.instance)
        val device = UiDevice.getInstance(instr)
        fun press(text: String) {
            val button = device.wait(Until.findObject(By.text(text)), 10_000)
            assertNotNull("нет кнопки $text на панели", button)
            button.click()
        }

        val downs = AtomicInteger()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            if (LiveTouchReader.isRunning() && !LiveTouchReader.isAvailable()) {
                LiveTouchReader.requestPermission()
                press("Allow all the time")
                repeat(50) { if (!LiveTouchReader.isAvailable()) Thread.sleep(100) }
            }
            val live = LiveTouchReader.isAvailable()
            scenario.onActivity { activity ->
                val view = View(activity)
                view.setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) downs.incrementAndGet()
                    true
                }
                activity.setContentView(view)
                FloatingOverlayService.start(activity)
            }
            val size = context.displaySize()
            val dev = if (!live) "" else shell("getevent -pl")
                .split(Regex("(?=add device \\d+:)"))
                .first { "multi_touch_1\"" in it }
                .let { Regex("add device \\d+: (\\S+)").find(it)!!.groupValues[1] }
            fun tap(x: Int, y: Int) {
                if (!live) { device.click(x, y); return }
                // С Shizuku запись идёт с сенсора, поэтому палец имитируем на нём же
                listOf("3 47 0", "3 57 7", "3 53 ${x * 32768L / size.x}", "3 54 ${y * 32768L / size.y}",
                    "3 58 500", "1 330 1", "0 0 0", "3 57 -1", "1 330 0", "0 0 0")
                    .forEach { shell("sendevent $dev $it") }
            }

            press("●")
            Thread.sleep(3000)
            tap(size.x / 2, size.y * 2 / 3)
            Thread.sleep(600)
            tap(size.x / 3, size.y * 3 / 4)
            Thread.sleep(600)
            assertEquals("игра должна получать касания только с Shizuku", if (live) 2 else 0, downs.get())
            press("⏹")

            assertNotNull("нет имени на панели",
                device.wait(Until.findObject(By.textContains("#1")), 10_000))
            downs.set(0)
            press("▶")
            Thread.sleep(3500)
            press("⏹")
            assertTrue("повтор не нажал на экран: ${downs.get()}", downs.get() >= 2)

            // Вторая запись получает следующий номер
            Thread.sleep(800)
            press("●")
            Thread.sleep(3000)
            tap(size.x / 2, size.y * 2 / 3)
            Thread.sleep(600)
            press("⏹")
            assertNotNull(device.wait(Until.findObject(By.textContains("#2")), 10_000))
            press("⇄")
            assertNotNull("⇄ не переключил запись",
                device.wait(Until.findObject(By.textContains("#1")), 5_000))
            FloatingOverlayService.stop(context)
        }
    }
}
