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
        // RESIZE_MODE_USER, as when a window is dragged
        return m.invoke(service, taskId, bounds, 1) as Boolean
    }

    private fun front(taskId: Int): Boolean {
        method("setFocusedTask", Int::class.javaPrimitiveType!!).invoke(service, taskId)
        return true
    }
}
