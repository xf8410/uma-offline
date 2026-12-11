package com.uma.offline

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity

/**
 * 自研宿主：不依赖官方 APK 的 Java 层。
 *
 * 通过反射调用 com.unity3d.player.UnityPlayer（来自 jniLibs 里的 libunity.so
 * 与 classes.jar 中的官方 Java 封装），完成 Unity 的初始化、生命周期、
 * 输入事件转发。
 *
 * 若 libunity 的 Java 封装未随包提供，会退化为 UnityHostFallback，
 * 由它用纯 JNI 方式启动（见 UnityHost.kt）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var host: UnityHost
    private lateinit var container: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterFullscreen()

        container = FrameLayout(this)
        setContentView(container)

        host = UnityHost.create(this, container)
        host.onCreate(savedInstanceState)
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

    override fun onResume() { super.onResume(); host.onResume() }
    override fun onPause() { host.onPause(); super.onPause() }
    override fun onDestroy() { host.onDestroy(); super.onDestroy() }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        host.onConfigurationChanged(newConfig)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterFullscreen()
        host.onWindowFocusChanged(hasFocus)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        host.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean =
        host.onKeyUp(keyCode, event) || super.onKeyUp(keyCode, event)

    override fun onTouchEvent(event: MotionEvent?): Boolean =
        host.onTouch(event) || super.onTouchEvent(event)
}
