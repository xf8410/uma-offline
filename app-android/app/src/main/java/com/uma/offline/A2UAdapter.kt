package com.uma.offline

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log
import org.json.JSONObject

/**
 * A2U（Animate to Unity）Flash 动画适配层。
 *
 * 背景：Cygames 用自研工具把 Flash(.swf) 转成 Unity 的 Timeline + Sprite 序列，
 * 运行时靠 IL2CPP 里的解释器驱动。官方 bundle 里的形态大致是：
 *
 *   uianimation/flash/<场景>/<动画名>           ← 定义（JSON/二进制时间轴）
 *   uianimation/flashcombine/action/<动作>      ← 动作合成
 *   uianimation/flashcombine/timeline/<时间轴>  ← 时间轴
 *   atlas/...                                   ← 图集（SpriteFrame）
 *
 * 自研适配分三步：
 *   1. 【当前】解析时间轴定义，建立 帧→变换/可见/贴图帧 的数据模型
 *   2. 【当前】纯 Android 侧渲染（Canvas + Bitmap 图集），不依赖 Unity
 *   3. 【后续】把渲染结果作为 Unity 纹理回灌，供 3D 场景内的 UI 使用
 *
 * 该类只负责"数据 + 时间推进"，不绑定具体渲染后端，
 * 渲染由 [A2URenderer] 实现（默认 CanvasRenderer）。
 */
object A2UAdapter {
    private const val TAG = "UmaA2U"

    /** 一条关键帧：在第 frame 帧（按 fps 换算）应用这些属性。 */
    data class Keyframe(
        val frame: Int,
        val target: String,
        val x: Float = 0f,
        val y: Float = 0f,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val rotation: Float = 0f,
        val alpha: Float = 1f,
        val visible: Boolean = true,
        val sprite: String? = null,
    )

    /** 一个可播放的 Flash 动画定义。 */
    data class Animation(
        val name: String,
        val fps: Float = 30f,
        val totalFrames: Int = 0,
        val keyframes: List<Keyframe> = emptyList(),
        val atlasName: String? = null,
    )

    /**
     * 解析官方 flash 定义。
     * 官方格式尚未完全逆向，这里先支持两种常见输入：
     *   - JSON（我们自己的中间格式，便于先跑通管线）
     *   - 无法识别时返回 null，交由调用方回退
     */
    fun parse(raw: ByteArray): Animation? {
        val text = runCatching { String(raw, Charsets.UTF_8) }.getOrNull() ?: return null
        if (!text.trimStart().startsWith("{")) {
            Log.w(TAG, "定义不是 JSON，暂时无法解析（长度 ${raw.size}）")
            return null
        }
        return runCatching {
            val o = JSONObject(text)
            val kfs = mutableListOf<Keyframe>()
            val arr = o.optJSONArray("keyframes") ?: return null
            for (i in 0 until arr.length()) {
                val k = arr.getJSONObject(i)
                kfs += Keyframe(
                    frame = k.optInt("frame", 0),
                    target = k.optString("target", ""),
                    x = k.optDouble("x", 0.0).toFloat(),
                    y = k.optDouble("y", 0.0).toFloat(),
                    scaleX = k.optDouble("sx", 1.0).toFloat(),
                    scaleY = k.optDouble("sy", 1.0).toFloat(),
                    rotation = k.optDouble("rot", 0.0).toFloat(),
                    alpha = k.optDouble("a", 1.0).toFloat(),
                    visible = k.optBoolean("v", true),
                    sprite = if (k.has("sprite") && !k.isNull("sprite")) k.optString("sprite") else null,
                )
            }
            Animation(
                name = o.optString("name", "unnamed"),
                fps = o.optDouble("fps", 30.0).toFloat(),
                totalFrames = o.optInt("frames", kfs.maxOfOrNull { it.frame } ?: 0),
                keyframes = kfs,
                atlasName = if (o.has("atlas") && !o.isNull("atlas")) o.optString("atlas") else null,
            )
        }.onFailure { Log.w(TAG, "解析失败: ${it.message}") }.getOrNull()
    }

    /** 时间推进：返回当前帧号（循环）。 */
    fun frameAt(anim: Animation, elapsedMs: Long): Int {
        if (anim.totalFrames <= 0) return 0
        val fps = if (anim.fps <= 0f) 30f else anim.fps
        val f = (elapsedMs * fps / 1000f).toInt()
        return f % anim.totalFrames
    }

    /** 取某目标在某帧生效的属性（取 <= frame 的最后一个关键帧）。 */
    fun stateAt(anim: Animation, target: String, frame: Int): Keyframe? =
        anim.keyframes
            .filter { it.target == target && it.frame <= frame }
            .maxByOrNull { it.frame }

    /** 渲染后端接口。 */
    interface A2URenderer {
        fun begin(canvas: Canvas)
        fun drawSprite(bitmap: Bitmap, x: Float, y: Float, sx: Float, sy: Float, rot: Float, alpha: Float)
        fun end()
    }

    /** 默认 Android 渲染实现（足够跑 UI 动画）。 */
    class CanvasRenderer(private val paint: Paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)) : A2URenderer {
        override fun begin(canvas: Canvas) {
            canvas.drawColor(0xFF000000.toInt())
        }

        override fun drawSprite(bitmap: Bitmap, x: Float, y: Float, sx: Float, sy: Float, rot: Float, alpha: Float) {
            paint.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
            val save = canvasHolder?.save() ?: 0
            canvasHolder?.translate(x, y)
            canvasHolder?.rotate(rot)
            canvasHolder?.scale(sx, sy)
            canvasHolder?.drawBitmap(bitmap, 0f, 0f, paint)
            canvasHolder?.restoreToCount(save)
        }

        override fun end() {}

        private var canvasHolder: Canvas? = null
        fun bind(c: Canvas) { canvasHolder = c }
    }
}
