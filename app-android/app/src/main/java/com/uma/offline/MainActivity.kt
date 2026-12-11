package com.uma.offline

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 自研宿主：把官方 UnityPlayer 挂到我们自己的 Activity 上。
 *
 * 屏幕上会一直叠加一个半透明日志面板，黑屏时能看清卡在哪一步。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var host: UnityHost
    private lateinit var container: FrameLayout
    private lateinit var overlay: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UmaLog.init(this)
        UmaLog.setListener { line -> runOnUiThread { appendOverlay(line) } }
        UmaLog.i("MainActivity.onCreate 开始")

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterFullscreen()

        container = FrameLayout(this)
        overlay = TextView(this).apply {
            setTextColor(0xFF00FF88.toInt())
            textSize = 9f
            setBackgroundColor(0xAA000000.toInt())
            setPadding(12, 12, 12, 12)
            maxLines = 18
        }

        val root = FrameLayout(this)
        root.addView(container, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
        setContentView(root)

        UmaLog.i("准备创建 UnityHost")
        host = try {
            UnityHost.create(this, container)
        } catch (t: Throwable) {
            UmaLog.e("UnityHost.create 抛异常", t)
            null!!
        }
        UmaLog.i("UnityHost 创建完成 -> ${host.javaClass.simpleName}")

        try {
            host.onCreate(savedInstanceState)
            UmaLog.i("host.onCreate 返回")
        } catch (t: Throwable) {
            UmaLog.e("host.onCreate 抛异常", t)
        }
    }

    private fun appendOverlay(line: String) {
        val cur = overlay.text?.toString() ?: ""
        val lines = (cur + "\n" + line).lines()
        overlay.text = lines.takeLast(18).joinToString("\n")
    }

    private fun enterFullscreen() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            (android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    override fun onResume() { super.onResume(); runCatching { host.onResume() } }
    override fun onPause() { runCatching { host.onPause() }; super.onPause() }
    override fun onDestroy() { runCatching { host.onDestroy() }; super.onDestroy() }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { host.onConfigurationChanged(newConfig) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterFullscreen()
        runCatching { host.onWindowFocusChanged(hasFocus) }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        runCatching { host.onKeyDown(keyCode, event) }.getOrDefault(false) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean =
        runCatching { host.onKeyUp(keyCode, event) }.getOrDefault(false) || super.onKeyUp(keyCode, event)

    override fun onTouchEvent(event: MotionEvent?): Boolean =
        runCatching { host.onTouch(event) }.getOrDefault(false) || super.onTouchEvent(event)
}
