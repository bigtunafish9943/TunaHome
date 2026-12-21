package com.tunastream.home

import android.graphics.Rect
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Runs inside the TV's debugging shell, started by TunaHome through [TvShell] the way scrcpy
 * starts its server: `app_process` with TunaHome's own APK on the class path. As the shell it
 * may do what no app may: put another app's window in or out of a window, place and size it,
 * and bring it forward. It reads one command per line and answers each with one line:
 *
 *   tasks                         -> "task <id> <package> <mode> <l> <t> <r> <b> <visible>" lines, then "ok"
 *   mode <taskId> <mode> [back]   -> 1 full screen, 5 window ("back": without bringing it forward)
 *   place <taskId> <l> <t> <r> <b>
 *   front <taskId>
 *   keep <topId> <focusId>          -> the first stays on top in sight, the second gets the remote
 *   focusable <taskId> 0|1          -> whether it may take the remote
 *   focus                           -> "focus <package>": the app whose window has the remote now
 *   usb-grant <package> <uid>       -> each controller adapter in Xbox mode (or an 8BitDo in its own
 *                                      mode): the app may always use
 *                                      it, and is its app ("granted <n>" lines, then ok)
 *   quit
 *
 * Android 10 and 11's activity task manager is used directly (a hidden interface, which is why
 * this only runs as the shell).
 */
object ShellTool {
    private val service: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isNotEmpty() && args[0] == "test-adbd") {
            TestAdbd.serve(args.getOrNull(1)?.toIntOrNull() ?: 5555)
            return
        }
        if (args.isNotEmpty() && args[0] != "serve") {
            println(answer(args.joinToString(" ")))
            return
        }
        val input = BufferedReader(InputStreamReader(System.`in`))
        while (true) {
            val line = input.readLine() ?: break
            if (line.trim() == "quit") break
            println(answer(line))
            System.out.flush()
        }
    }

    private fun answer(line: String): String = try {
        val p = line.trim().split(Regex("\\s+"))
        when (p[0]) {
            "tasks" -> tasks() + "ok"
            "mode" -> ok(setMode(p[1].toInt(), p[2].toInt(), p.getOrNull(3) != "back"))
            "place" -> ok(place(p[1].toInt(), Rect(p[2].toInt(), p[3].toInt(), p[4].toInt(), p[5].toInt())))
            "front" -> ok(front(p[1].toInt()))
            "keep" -> keep(p[1].toInt(), p[2].toInt())
            "focusable" -> ok(focusable(p[1].toInt(), p[2] == "1"))
            "usb-grant" -> usbGrant(p[1], p[2].toInt())
            "focus" -> "focus ${currentFocus()?.substringAfter(" u0 ", "")?.substringBefore("/")?.takeIf { it.isNotEmpty() } ?: "-"}\nok"
            "ping" -> "ok"
            else -> "error unknown ${p[0]}"
        }
    } catch (e: Throwable) {
        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
        "error ${cause.javaClass.simpleName}: ${cause.message?.replace('\n', ' ')}"
    }

    private fun ok(done: Boolean) = if (done) "ok" else "error refused"

    private fun method(name: String, vararg types: Class<*>) = service.javaClass.getMethod(name, *types)

    /** Every task on the screen, newest first. */
    private fun tasks(): String {
        @Suppress("UNCHECKED_CAST")
        val list = try {
            method("getTasks", Int::class.javaPrimitiveType!!).invoke(service, 30)
        } catch (e: NoSuchMethodException) {
            method("getFilteredTasks", Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
                .invoke(service, 30, false)
        } as List<Any>
        val out = StringBuilder()
        for (info in list) {
            val c = info.javaClass
            val id = c.getField("taskId").getInt(info)
            val base = (c.getField("baseActivity").get(info) as? android.content.ComponentName)
                ?: (c.getField("topActivity").get(info) as? android.content.ComponentName)
            val config = c.getField("configuration").get(info) as android.content.res.Configuration
            val wc = config.javaClass.getField("windowConfiguration").get(config)
            val mode = wc.javaClass.getMethod("getWindowingMode").invoke(wc) as Int
            val bounds = wc.javaClass.getMethod("getBounds").invoke(wc) as Rect
            val visible = try {
                c.getField("isVisible").getBoolean(info)
            } catch (e: Exception) {
                true
            }
            out.append("task $id ${base?.packageName ?: "-"} $mode ${bounds.left} ${bounds.top} ${bounds.right} ${bounds.bottom} $visible\n")
        }
        return out.toString()
    }

    private fun setMode(taskId: Int, mode: Int, toFront: Boolean): Boolean =
        method("setTaskWindowingMode", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
            .invoke(service, taskId, mode, toFront) as Boolean

    private fun place(taskId: Int, bounds: Rect): Boolean {
        val m = method("resizeTask", Int::class.javaPrimitiveType!!, Rect::class.java, Int::class.javaPrimitiveType!!)
        // RESIZE_MODE_USER, as when a window is dragged. Its answer only says whether the app had to
        // start its screen again to fit (it's still placed either way); a task that can't be found
        // or resized throws, which is the real refusal.
        m.invoke(service, taskId, bounds, 1)
        return true
    }

    private fun front(taskId: Int): Boolean {
        method("setFocusedTask", Int::class.javaPrimitiveType!!).invoke(service, taskId)
        // On top as well: Android skips the above for an app it counts as focused already,
        // while another window is on top of it with the remote
        try {
            val t = token(taskId)
            transaction { wct, c, tc -> c.getMethod("reorder", tc, Boolean::class.javaPrimitiveType!!).invoke(wct, t, true) }
        } catch (e: Throwable) {
            // Not on this TV: brought forward as above
        }
        return true
    }

    // A window that stays on top without the remote (the corner one, while the big one under it
    // has the remote): Android gives the remote to the top window that may take it, so the top
    // one is made one that may not, and put back on top. Android 11's window organizer does it.

    private fun rawTasks(): List<Any> {
        @Suppress("UNCHECKED_CAST")
        return try {
            method("getTasks", Int::class.javaPrimitiveType!!).invoke(service, 30)
        } catch (e: NoSuchMethodException) {
            method("getFilteredTasks", Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
                .invoke(service, 30, false)
        } as List<Any>
    }

    private fun token(taskId: Int): Any {
        val info = rawTasks().firstOrNull { it.javaClass.getField("taskId").getInt(it) == taskId }
            ?: throw IllegalStateException("no task $taskId")
        return info.javaClass.getField("token").get(info) ?: throw IllegalStateException("no token")
    }

    private fun transaction(fill: (Any, Class<*>, Class<*>) -> Unit) {
        val wctClass = Class.forName("android.window.WindowContainerTransaction")
        val tokenClass = Class.forName("android.window.WindowContainerToken")
        val wct = wctClass.getConstructor().newInstance()
        fill(wct, wctClass, tokenClass)
        val controller = method("getWindowOrganizerController").invoke(service)!!
        controller.javaClass.getMethod("applyTransaction", wctClass).invoke(controller, wct)
    }

    private fun focusable(taskId: Int, on: Boolean): Boolean {
        val t = token(taskId)
        transaction { wct, c, tc -> c.getMethod("setFocusable", tc, Boolean::class.javaPrimitiveType!!).invoke(wct, t, on) }
        return true
    }

    /** [top] stays on top, where it can be seen, and [focus] (under it) gets the remote. */
    private fun keep(top: Int, focus: Int): String {
        val t = token(top)
        val pkg = packageOf(focus)
        front(focus)
        transaction { wct, c, tc -> c.getMethod("setFocusable", tc, Boolean::class.javaPrimitiveType!!).invoke(wct, t, false) }
        // Back on top: by the organizer where it allows it, otherwise as a window brought forward
        // (which, as it may no longer take the remote, leaves the remote where it is)
        val how = try {
            transaction { wct, c, tc -> c.getMethod("reorder", tc, Boolean::class.javaPrimitiveType!!).invoke(wct, t, true) }
            null
        } catch (e: Throwable) {
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            setMode(top, 5, true)
            "raised (${cause.javaClass.simpleName})"
        }
        // Where the remote really is: some TVs give it to whatever window is on top, whatever the
        // organizer says. Then this is undone (the caller brings the other forward instead), so
        // the remote always ends up where it was sent.
        var f: String? = null
        for (i in 0 until 8) {
            Thread.sleep(150)
            f = currentFocus()
            if (pkg != null && f != null && !f.contains("$pkg/")) break
        }
        if (pkg != null && f != null && !f.contains("$pkg/")) {
            // Undone: the corner one may take the remote again, and the other goes on top by the
            // organizer (Android takes it as focused already, so bringing it forward the usual
            // way would do nothing), where it has the remote
            val ft = token(focus)
            transaction { wct, c, tc ->
                c.getMethod("setFocusable", tc, Boolean::class.javaPrimitiveType!!).invoke(wct, t, true)
                c.getMethod("reorder", tc, Boolean::class.javaPrimitiveType!!).invoke(wct, ft, true)
            }
            try {
                front(focus)
            } catch (e: Throwable) {
                // On top already, which is what counts
            }
            return "error the remote stayed with the window on top (${f.substringAfter("u0 ").substringBefore("/")}); the other brought forward instead"
        }
        return if (how == null) "ok" else "$how\nok"
    }

    /**
     * The TV's USB service, as the shell may use it: [pkg] (uid [uid]) may use each controller
     * adapter in Xbox mode from now on, and is the app for it, so Android never asks again (as
     * ticking "always" would do). Only adapters with an Xbox 360 controller interface.
     */
    private fun usbGrant(pkg: String, uid: Int): String {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "usb") as android.os.IBinder
        val usb = Class.forName("android.hardware.usb.IUsbManager\$Stub").getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, binder)!!
        val bundle = android.os.Bundle()
        usb.javaClass.getMethod("getDeviceList", android.os.Bundle::class.java).invoke(usb, bundle)
        val user = uid / 100_000
        val out = StringBuilder()
        var n = 0
        for (key in bundle.keySet()) {
            @Suppress("DEPRECATION")
            val device = bundle.getParcelable<android.hardware.usb.UsbDevice>(key) ?: continue
            val xbox = (0 until device.interfaceCount).any {
                val f = device.getInterface(it)
                f.interfaceClass == 255 && f.interfaceSubclass == 93 && f.interfaceProtocol == 1
            }
            // (and an 8BitDo in its own mode, which TunaHome also runs when Android doesn't)
            val eightBitDo = device.vendorId == 0x2dc8 && (device.productId == 0x6012 || device.productId == 0x6013)
            if (!xbox && !eightBitDo) continue
            usb.javaClass.getMethod("grantDevicePermission", android.hardware.usb.UsbDevice::class.java, Int::class.javaPrimitiveType)
                .invoke(usb, device, uid)
            try {
                usb.javaClass.getMethod("setDevicePackage", android.hardware.usb.UsbDevice::class.java, String::class.java, Int::class.javaPrimitiveType)
                    .invoke(usb, device, pkg, user)
            } catch (e: Throwable) {
                // Access for now is what counts; being its app only saves the next question
            }
            n++
            out.append("granted ${device.deviceName}\n")
        }
        return out.append("ok").toString()
    }

    private fun packageOf(taskId: Int): String? = rawTasks().firstOrNull { it.javaClass.getField("taskId").getInt(it) == taskId }?.let {
        ((it.javaClass.getField("baseActivity").get(it) ?: it.javaClass.getField("topActivity").get(it)) as? android.content.ComponentName)?.packageName
    }

    /** The window with the remote now, as the window manager says ("Window{... u0 pkg/activity}"). */
    private fun currentFocus(): String? = try {
        val p = ProcessBuilder("dumpsys", "window", "displays").redirectErrorStream(true).start()
        val line = p.inputStream.bufferedReader().useLines { lines -> lines.firstOrNull { it.contains("mCurrentFocus=") } }
        p.destroy()
        line?.trim()
    } catch (e: Exception) {
        null
    }
}

/**
 * For the automatic checks on each build only: the emulator's debugging connection doesn't
 * listen on the network, so this stands in for it (run as the shell by the check, never by
 * TunaHome): the same messages as the TV's own, any key allowed, each "shell:" or "exec:"
 * command run as the shell. TunaHome's own code then drives everything as it would on a TV.
 */
object TestAdbd {
    private const val A_CNXN = 0x4e584e43
    private const val A_AUTH = 0x48545541
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257

    private class Msg(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun read(input: java.io.DataInputStream): Msg {
        val h = ByteArray(24)
        input.readFully(h)
        val b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val c = b.int
        val a0 = b.int
        val a1 = b.int
        val n = b.int
        val data = ByteArray(n)
        input.readFully(data)
        return Msg(c, a0, a1, data)
    }

    private class Conn(val socket: java.net.Socket) {
        val input = java.io.DataInputStream(socket.getInputStream().buffered())
        val output = socket.getOutputStream().buffered()
        fun send(c: Int, a0: Int, a1: Int, data: ByteArray = ByteArray(0)) = synchronized(output) {
            var sum = 0
            for (x in data) sum += x.toInt() and 0xff
            output.write(java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(c).putInt(a0).putInt(a1).putInt(data.size).putInt(sum).putInt(c xor -1).array())
            output.write(data)
            output.flush()
        }
    }

    private class Stream(val id: Int, val peer: Int, val process: Process) {
        val canSend = java.util.concurrent.Semaphore(1)
        @Volatile var closed = false
    }

    fun serve(port: Int) {
        val server = java.net.ServerSocket(port, 50, java.net.InetAddress.getByName("127.0.0.1"))
        println("test adbd on $port")
        System.out.flush()
        while (true) {
            val socket = server.accept()
            Thread { handle(Conn(socket)) }.start()
        }
    }

    private fun handle(conn: Conn) {
        val streams = java.util.concurrent.ConcurrentHashMap<Int, Stream>()
        var next = 1000
        try {
            while (true) {
                val m = read(conn.input)
                when (m.command) {
                    A_CNXN -> conn.send(A_AUTH, 1, 0, ByteArray(20) { (it * 13).toByte() })
                    A_AUTH -> conn.send(A_CNXN, 0x01000000, 256 * 1024, "device::ro.product.name=tunahome-check;\u0000".toByteArray())
                    A_OPEN -> {
                        val service = String(m.data).trimEnd('\u0000')
                        val command = service.substringAfter(':')
                        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
                        val s = Stream(++next, m.arg0, process)
                        streams[s.id] = s
                        conn.send(A_OKAY, s.id, s.peer)
                        Thread {
                            val buf = ByteArray(4096)
                            try {
                                while (true) {
                                    val n = process.inputStream.read(buf)
                                    if (n < 0) break
                                    s.canSend.acquire()
                                    if (s.closed) break
                                    conn.send(A_WRTE, s.id, s.peer, buf.copyOf(n))
                                }
                            } catch (e: Exception) {
                                // Closed
                            }
                            if (!s.closed) {
                                s.closed = true
                                try {
                                    conn.send(A_CLSE, s.id, s.peer)
                                } catch (e: Exception) {
                                    // The other side went
                                }
                            }
                            streams.remove(s.id)
                        }.start()
                    }
                    A_WRTE -> streams[m.arg1]?.let {
                        try {
                            it.process.outputStream.write(m.data)
                            it.process.outputStream.flush()
                        } catch (e: Exception) {
                            // The command ended
                        }
                        conn.send(A_OKAY, it.id, it.peer)
                    }
                    A_OKAY -> streams[m.arg1]?.canSend?.release()
                    A_CLSE -> streams.remove(m.arg1)?.let {
                        it.closed = true
                        it.canSend.release()
                        try {
                            it.process.outputStream.close()
                        } catch (e: Exception) {
                            // Already closed
                        }
                        Thread {
                            Thread.sleep(3000)
                            it.process.destroy()
                        }.start()
                    }
                }
            }
        } catch (e: Exception) {
            // The client went: its commands end with it
            streams.values.forEach {
                try {
                    it.process.outputStream.close()
                } catch (x: Exception) {
                    // Already closed
                }
                it.process.destroy()
            }
            try {
                conn.socket.close()
            } catch (x: Exception) {
                // Already closed
            }
        }
    }
}
