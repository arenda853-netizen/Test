package com.smartclicker.app.shizuku

import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.Keep
import java.io.FileInputStream
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Работает в процессе Shizuku с правами shell: только так можно читать сенсор,
 * не перехватывая касания. Отдаёт приложению сырые input_event через pipe.
 */
@Keep
class UserInputService : IInputService.Stub() {

    override fun describe(): String =
        Runtime.getRuntime().exec(arrayOf("getevent", "-pl"))
            .inputStream.bufferedReader().use { it.readText() }

    override fun eventSize(): Int = if (Process.is64Bit()) 24 else 16

    override fun open(path: String): ParcelFileDescriptor {
        require(path.matches(Regex("/dev/input/event\\d+")))
        val input = FileInputStream(path)
        val (read, write) = ParcelFileDescriptor.createPipe()
        thread(isDaemon = true) {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    input.use {
                        val buffer = ByteArray(eventSize() * 64)
                        while (true) {
                            val n = it.read(buffer)
                            if (n <= 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
        }
        return read
    }

    override fun destroy() {
        exitProcess(0)
    }
}
