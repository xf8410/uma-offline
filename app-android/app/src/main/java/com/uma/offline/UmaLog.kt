package com.uma.offline

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把关键日志同时写到：
 *  1. logcat
 *  2. 屏幕（通过 listener）
 *  3. 文件（getExternalFilesDir()/uma.log，可直接用文件管理器看）
 *
 * 这样黑屏时也能知道卡在哪。
 */
object UmaLog {
    private const val TAG = "Uma"
    private var file: File? = null
    private val buf = StringBuilder()
    private var listener: ((String) -> Unit)? = null

    fun init(ctx: Context) {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        dir.mkdirs()
        file = File(dir, "uma.log").apply { writeText("") }
    }

    fun setListener(l: ((String) -> Unit)?) { listener = l }

    fun i(msg: String) = write("I", msg)
    fun w(msg: String) = write("W", msg)
    fun e(msg: String, t: Throwable? = null) {
        write("E", msg + (t?.let { "\n" + Log.getStackTraceString(it) } ?: ""))
    }

    private fun write(level: String, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$ts $level $msg"
        Log.println(
            when (level) { "E" -> Log.ERROR; "W" -> Log.WARN; else -> Log.INFO },
            TAG, msg
        )
        synchronized(buf) {
            buf.append(line).append('\n')
        }
        runCatching { file?.appendText(line + "\n") }
        listener?.invoke(line)
    }

    fun dump(): String = synchronized(buf) { buf.toString() }
}
