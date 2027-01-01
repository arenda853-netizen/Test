package com.smartclicker.app.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.smartclicker.app.domain.model.GestureType
import com.smartclicker.app.utils.Constants
import com.smartclicker.app.utils.Logger
import com.smartclicker.app.utils.displaySize
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import rikka.shizuku.Shizuku

/** Читает касания прямо с сенсора: игра получает их как обычно, а мы только наблюдаем */
class LiveTouchReader(
    private val context: Context,
    private val isPanel: (Int, Int) -> Boolean,
    private val onTouch: (GestureType, Int, Float, Float, Long) -> Unit
) {
    private class Device(val path: String, val minX: Int, val maxX: Int, val minY: Int, val maxY: Int)

    /** Состояние одного пальца (MT slot) */
    private class Slot {
        var rawX = 0
        var rawY = 0
        var pendingDown = false
        var pendingUp = false
        var moved = false
        var active = false
        var ignored = false
        var x = 0f
        var y = 0f
        var pointerId = 0
    }

    private val handler = Handler(Looper.getMainLooper())
    private var service: IInputService? = null
    private var running = false
    /** true, когда сенсор реально открыт и читается */
    var ready = false
        private set
    private var generation = 0
    private val pipes = mutableListOf<ParcelFileDescriptor>()
    private val slots = HashMap<String, Slot>()
    private var lastTime = 0L

    private val args by lazy {
        @Suppress("DEPRECATION")
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        Shizuku.UserServiceArgs(ComponentName(context.packageName, UserInputService::class.java.name))
            .daemon(false)
            .processNameSuffix("input")
            .version(version)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IInputService.Stub.asInterface(binder)
            if (running) listen()
        }

        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    /** true, если Shizuku запущен и разрешён: тогда экран можно не перекрывать */
    fun start(): Boolean {
        if (!isAvailable()) return false
        running = true
        ready = false
        slots.clear()
        return runCatching {
            if (service != null) listen() else Shizuku.bindUserService(args, connection)
            true
        }.getOrElse {
            Logger.e(Constants.TAG, "Shizuku bind failed", it)
            running = false
            false
        }
    }

    /** Отпускает ещё прижатые пальцы, чтобы удержание не пропало из записи */
    fun stop() {
        if (!running) return
        running = false
        generation++
        val now = SystemClock.uptimeMillis()
        slots.values.filter { it.active && !it.ignored }.forEach {
            onTouch(GestureType.UP, it.pointerId, it.x, it.y, maxOf(now, lastTime))
        }
        slots.clear()
        pipes.forEach { runCatching { it.close() } }
        pipes.clear()
    }

    private fun listen() {
        val s = service ?: return
        val current = ++generation
        runCatching {
            val devices = parse(s.describe())
            if (devices.isEmpty()) Logger.e(Constants.TAG, "Touchscreen not found")
            val size = s.eventSize()
            devices.forEach { device ->
                val pipe = s.open(device.path)
                pipes.add(pipe)
                read(device, pipe, size, current)
            }
            ready = devices.isNotEmpty()
            Logger.i(Constants.TAG, "Live recording from ${devices.map { it.path }}")
        }.onFailure { Logger.e(Constants.TAG, "Live recording failed", it) }
    }

    /** Сенсоры с мультитачем; если есть помеченные как «экранные», берём только их */
    private fun parse(dump: String): List<Device> {
        val found = dump.split(Regex("(?=add device \\d+:)")).mapNotNull { block ->
            val path = Regex("add device \\d+: (\\S+)").find(block)?.groupValues?.get(1)
                ?: return@mapNotNull null
            fun range(axis: String): Pair<Int, Int>? =
                Regex("$axis\\s*:.*?min (-?\\d+), max (-?\\d+)").find(block)
                    ?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
            val x = range("ABS_MT_POSITION_X") ?: return@mapNotNull null
            val y = range("ABS_MT_POSITION_Y") ?: return@mapNotNull null
            ("INPUT_PROP_DIRECT" in block) to Device(path, x.first, x.second, y.first, y.second)
        }
        return found.filter { it.first }.ifEmpty { found }.map { it.second }
    }

    private fun read(device: Device, pipe: ParcelFileDescriptor, size: Int, current: Int) = thread(isDaemon = true) {
        var slot = 0
        var offset: Long? = null
        runCatching {
            val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipe))
            val buffer = ByteArray(size)
            val bytes = ByteBuffer.wrap(buffer).order(ByteOrder.nativeOrder())
            while (current == generation) {
                input.readFully(buffer)
                val seconds = if (size == 24) bytes.getLong(0) else bytes.getInt(0).toLong()
                val micros = if (size == 24) bytes.getLong(8) else bytes.getInt(4).toLong()
                val type = bytes.getShort(size - 8).toInt()
                val code = bytes.getShort(size - 6).toInt()
                val value = bytes.getInt(size - 4)
                val kernel = seconds * 1000 + micros / 1000
                val time = kernel + (offset ?: (SystemClock.uptimeMillis() - kernel).also { offset = it })
                handler.post {
                    if (current != generation) return@post
                    if (type == EV_ABS) {
                        if (code == ABS_MT_SLOT) slot = value else update(device, slot, code, value)
                    } else if (type == EV_SYN && code == SYN_REPORT) {
                        flush(device, time)
                    }
                }
            }
        }
    }

    private fun slot(device: Device, index: Int) =
        slots.getOrPut("${device.path}:$index") { Slot().also { it.pointerId = index } }

    private fun update(device: Device, index: Int, code: Int, value: Int) {
        val s = slot(device, index)
        when (code) {
            ABS_MT_POSITION_X -> { s.rawX = value; s.moved = true }
            ABS_MT_POSITION_Y -> { s.rawY = value; s.moved = true }
            ABS_MT_TRACKING_ID -> if (value == -1) s.pendingUp = true else s.pendingDown = true
        }
    }

    /** SYN_REPORT: кадр сенсора собран, превращаем его в события записи */
    private fun flush(device: Device, time: Long) {
        lastTime = time
        slots.filterKeys { it.startsWith(device.path + ":") }.values.forEach { s ->
            if (s.pendingDown) {
                val (x, y) = toScreen(device, s.rawX, s.rawY)
                s.x = x
                s.y = y
                s.active = true
                // Нажатия по самой панели кликера в запись не попадают
                s.ignored = isPanel(x.toInt(), y.toInt())
                if (!s.ignored) onTouch(GestureType.DOWN, s.pointerId, x, y, time)
            } else if (s.active && s.moved) {
                val (x, y) = toScreen(device, s.rawX, s.rawY)
                s.x = x
                s.y = y
                if (!s.ignored) onTouch(GestureType.MOVE, s.pointerId, x, y, time)
            }
            if (s.pendingUp && s.active) {
                if (!s.ignored) onTouch(GestureType.UP, s.pointerId, s.x, s.y, time)
                s.active = false
            }
            s.pendingDown = false
            s.pendingUp = false
            s.moved = false
        }
    }

    /** Сенсор всегда в «родной» ориентации телефона; поворачиваем под текущий экран */
    private fun toScreen(d: Device, rawX: Int, rawY: Int): Pair<Float, Float> {
        val rotation = context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY).rotation
        val size: Point = context.displaySize()
        val sideways = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        val w = (if (sideways) size.y else size.x).toFloat()
        val h = (if (sideways) size.x else size.y).toFloat()
        val x = (rawX - d.minX) * w / (d.maxX - d.minX + 1)
        val y = (rawY - d.minY) * h / (d.maxY - d.minY + 1)
        return when (rotation) {
            Surface.ROTATION_90 -> y to (w - x)
            Surface.ROTATION_180 -> (w - x) to (h - y)
            Surface.ROTATION_270 -> (h - y) to x
            else -> x to y
        }
    }

    companion object {
        private const val EV_SYN = 0
        private const val EV_ABS = 3
        private const val SYN_REPORT = 0
        private const val ABS_MT_SLOT = 0x2f
        private const val ABS_MT_POSITION_X = 0x35
        private const val ABS_MT_POSITION_Y = 0x36
        private const val ABS_MT_TRACKING_ID = 0x39

        fun isRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

        fun isAvailable(): Boolean = runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        fun requestPermission() {
            runCatching { Shizuku.requestPermission(1) }
        }
    }
}
