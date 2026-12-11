package com.uma.offline

import android.app.Activity
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Unity 启动适配层。
 *
 * 目标：不依赖官方 UnityPlayerActivity 的子类化，而是用反射直接实例化
 * com.unity3d.player.UnityPlayer（Unity 导出工程自带的 Java 封装，
 * 它内部 JNI 调用 libunity.so）。
 *
 * 只要 jniLibs 里放了 libunity.so、libil2cpp.so、libmain.so，
 * 且 classes 里有 com.unity3d.player.* 这套官方封装（从 APK 的 classes.dex 提取成 jar），
 * 就能把 Unity 跑在我们自己的 Activity 上。
 */
interface UnityHost {
    fun onCreate(savedInstanceState: Bundle?)
    fun onResume()
    fun onPause()
    fun onDestroy()
    fun onConfigurationChanged(cfg: Configuration)
    fun onWindowFocusChanged(focus: Boolean)
    fun onKeyDown(code: Int, e: KeyEvent?): Boolean
    fun onKeyUp(code: Int, e: KeyEvent?): Boolean
    fun onTouch(e: MotionEvent?): Boolean

    companion object {
        private const val TAG = "UmaUnityHost"

        fun create(activity: Activity, container: FrameLayout): UnityHost {
            // 优先：官方 UnityPlayer 封装存在则使用
            return try {
                Class.forName("com.unity3d.player.UnityPlayer")
                Log.i(TAG, "找到 com.unity3d.player.UnityPlayer，走反射宿主")
                ReflectiveUnityHost(activity, container)
            } catch (t: Throwable) {
                Log.w(TAG, "未找到 UnityPlayer 封装，退化到占位宿主: ${t.message}")
                PlaceholderHost(activity, container)
            }
        }
    }
}

/** 用反射驱动官方 UnityPlayer 的宿主实现。 */
private class ReflectiveUnityHost(
    private val activity: Activity,
    private val container: FrameLayout,
) : UnityHost {

    private var player: Any? = null
    private var playerView: View? = null

    private val cls: Class<*> = Class.forName("com.unity3d.player.UnityPlayer")
    private val currentActivityField = runCatching {
        cls.getDeclaredField("currentActivity").apply { isAccessible = true }
    }.getOrNull()

    init {
        try {
            // UnityPlayer(Activity) 构造
            val ctor = cls.getConstructor(Activity::class.java)
            val p = ctor.newInstance(activity)
            player = p

            currentActivityField?.set(null, activity)

            // UnityPlayer 本身是 FrameLayout 子类，可直接作为 View 使用
            if (p is View) {
                playerView = p
                container.addView(
                    p,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            } else {
                // 老版本需要 getView()
                val getView = cls.getMethod("getView")
                val v = getView.invoke(p) as? View
                if (v != null) {
                    playerView = v
                    container.addView(
                        v,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
            }
            Log.i("UmaUnityHost", "UnityPlayer 实例化成功: ${p.javaClass.name}")
        } catch (t: Throwable) {
            Log.e("UmaUnityHost", "UnityPlayer 实例化失败", t)
        }
    }

    private fun call(name: String, vararg args: Pair<Class<*>, Any?>) {
        val p = player ?: return
        val types = args.map { it.first }.toTypedArray()
        val values = args.map { it.second }.toTypedArray()
        runCatching { cls.getMethod(name, *types).invoke(p, *values) }
            .onFailure { Log.w("UmaUnityHost", "调用 $name 失败: ${it.message}") }
    }

    override fun onCreate(b: Bundle?) {
        call("onCreate", Bundle::class.java to b)
    }

    override fun onResume() = call("onResume")
    override fun onPause() = call("onPause")
    override fun onDestroy() {
        call("quit")
        call("destroy")
        player = null
        playerView = null
    }

    override fun onConfigurationChanged(cfg: Configuration) =
        call("configurationChanged", Configuration::class.java to cfg)

    override fun onWindowFocusChanged(focus: Boolean) =
        call("windowFocusChanged", Boolean::class.javaPrimitiveType!! to focus)

    override fun onKeyDown(code: Int, e: KeyEvent?): Boolean {
        val p = player ?: return false
        return runCatching {
            cls.getMethod("onKeyDown", Int::class.javaPrimitiveType, KeyEvent::class.java)
                .invoke(p, code, e) as? Boolean ?: false
        }.getOrDefault(false)
    }

    override fun onKeyUp(code: Int, e: KeyEvent?): Boolean {
        val p = player ?: return false
        return runCatching {
            cls.getMethod("onKeyUp", Int::class.javaPrimitiveType, KeyEvent::class.java)
                .invoke(p, code, e) as? Boolean ?: false
        }.getOrDefault(false)
    }

    override fun onTouch(e: MotionEvent?): Boolean {
        val v = playerView ?: return false
        return v.dispatchTouchEvent(e)
    }
}

/** 没有 Unity 封装时的占位实现：显示一行提示，不崩溃。 */
private class PlaceholderHost(
    private val activity: Activity,
    private val container: FrameLayout,
) : UnityHost {
    private val tv = android.widget.TextView(activity).apply {
        text = """
            引擎未就绪

            缺少 com.unity3d.player.UnityPlayer
            请把官方 classes.jar 放进 libs/，
            并把 libunity.so / libil2cpp.so / libmain.so
            放进 jniLibs/arm64-v8a/
        """.trimIndent()
        setTextColor(0xFFFFFFFF.toInt())
        textSize = 15f
        gravity = android.view.Gravity.CENTER
    }

    init { container.addView(tv) }

    override fun onCreate(savedInstanceState: Bundle?) {}
    override fun onResume() {}
    override fun onPause() {}
    override fun onDestroy() {}
    override fun onConfigurationChanged(cfg: Configuration) {}
    override fun onWindowFocusChanged(focus: Boolean) {}
    override fun onKeyDown(code: Int, e: KeyEvent?) = false
    override fun onKeyUp(code: Int, e: KeyEvent?) = false
    override fun onTouch(e: MotionEvent?) = false
}
