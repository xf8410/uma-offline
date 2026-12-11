package com.uma.offline

import android.app.Activity
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Unity 启动适配层。
 *
 * 不继承官方 UnityPlayerActivity，而是用反射实例化
 * com.unity3d.player.UnityPlayer（Unity 导出工程自带的 Java 封装，
 * 内部 JNI 调 libunity.so）。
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
        fun create(activity: Activity, container: FrameLayout): UnityHost {
            return try {
                Class.forName("com.unity3d.player.UnityPlayer")
                UmaLog.i("找到 com.unity3d.player.UnityPlayer，走反射宿主")
                ReflectiveUnityHost(activity, container)
            } catch (t: Throwable) {
                UmaLog.w("未找到 UnityPlayer 封装，退化占位: ${t.message}")
                PlaceholderHost(activity, container)
            }
        }
    }
}

private class ReflectiveUnityHost(
    private val activity: Activity,
    private val container: FrameLayout,
) : UnityHost {

    private var player: Any? = null
    private var playerView: View? = null
    private val cls: Class<*> = Class.forName("com.unity3d.player.UnityPlayer")

    init {
        try {
            val ctor = cls.getConstructor(Activity::class.java)
            val p = ctor.newInstance(activity)
            player = p
            UmaLog.i("UnityPlayer 实例化成功: ${p.javaClass.name}")

            runCatching {
                cls.getDeclaredField("currentActivity").apply { isAccessible = true }.set(null, activity)
            }

            if (p is View) {
                playerView = p
                container.addView(p, ViewGroup.LayoutParams(-1, -1))
                UmaLog.i("UnityPlayer 本身是 View，已加入容器")
            } else {
                val getView = cls.getMethod("getView")
                val v = getView.invoke(p) as? View
                if (v != null) {
                    playerView = v
                    container.addView(v, ViewGroup.LayoutParams(-1, -1))
                    UmaLog.i("通过 getView() 拿到 View，已加入容器")
                } else {
                    UmaLog.w("UnityPlayer 既不是 View，getView() 也返回 null")
                }
            }
        } catch (t: Throwable) {
            UmaLog.e("UnityPlayer 实例化失败", t)
        }
    }

    private fun call(name: String, vararg args: Pair<Class<*>, Any?>) {
        val p = player ?: return
        val types = args.map { it.first }.toTypedArray()
        val values = args.map { it.second }.toTypedArray()
        runCatching { cls.getMethod(name, *types).invoke(p, *values) }
            .onFailure { UmaLog.w("调用 $name 失败: ${it.message}") }
    }

    override fun onCreate(b: Bundle?) = call("onCreate", Bundle::class.java to b)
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

    override fun onTouch(e: MotionEvent?): Boolean =
        playerView?.dispatchTouchEvent(e) ?: false
}

private class PlaceholderHost(
    activity: Activity,
    container: FrameLayout,
) : UnityHost {
    init {
        val tv = android.widget.TextView(activity).apply {
            text = "引擎未就绪\n\n缺少 com.unity3d.player.UnityPlayer\n请检查 libs/unity-classes.jar"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            gravity = android.view.Gravity.CENTER
        }
        container.addView(tv)
    }

    override fun onCreate(s: Bundle?) {}
    override fun onResume() {}
    override fun onPause() {}
    override fun onDestroy() {}
    override fun onConfigurationChanged(c: Configuration) {}
    override fun onWindowFocusChanged(f: Boolean) {}
    override fun onKeyDown(c: Int, e: KeyEvent?) = false
    override fun onKeyUp(c: Int, e: KeyEvent?) = false
    override fun onTouch(e: MotionEvent?) = false
}
