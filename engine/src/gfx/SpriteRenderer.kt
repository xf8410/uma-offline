package com.umameta.engine.gfx

import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class UvRect(
    val u0: Float, val v0: Float, val u1: Float, val v1: Float,
    val wPx: Int = 0, val hPx: Int = 0
)

class SpriteAtlas(val texture: Int, val width: Int, val height: Int) {
    private val map = HashMap<String, UvRect>()

    fun add(name: String, x: Int, y: Int, w: Int, h: Int) {
        map[name] = UvRect(
            x.toFloat() / width, y.toFloat() / height,
            (x + w).toFloat() / width, (y + h).toFloat() / height,
            w, h
        )
    }

    operator fun get(name: String): UvRect = map[name] ?: error("图集里没有 $name")
    fun contains(name: String) = map.containsKey(name)
}

/**
 * 2D 精灵合批。顶点格式：x y u v r g b a（8 float / 32 字节）
 * 屏幕坐标：左上原点、y 向下。
 */
class SpriteRenderer(private val maxQuads: Int = 2048) {
    private val vao = IntArray(1)
    private val vbo = IntArray(1)
    private val ebo = IntArray(1)

    private val vbuf = FloatArray(maxQuads * 4 * 8)
    private val idx = ShortArray(maxQuads * 6)
    private val staging: ByteBuffer =
        ByteBuffer.allocateDirect(maxQuads * 4 * 32).order(ByteOrder.nativeOrder())

    private var quadCount = 0
    private var currentTex = -1
    private var proj = FloatArray(16)

    private var program = 0
    private var uProj = -1
    private var uTex = -1

    init {
        for (q in 0 until maxQuads) {
            val v = q * 4; val o = q * 6
            idx[o] = v.toShort(); idx[o + 1] = (v + 1).toShort(); idx[o + 2] = (v + 2).toShort()
            idx[o + 3] = v.toShort(); idx[o + 4] = (v + 2).toShort(); idx[o + 5] = (v + 3).toShort()
        }
        GLES30.glGenVertexArrays(1, vao, 0)
        GLES30.glBindVertexArray(vao[0])
        GLES20.glGenBuffers(1, vbo, 0); GLES20.glGenBuffers(1, ebo, 0)

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, maxQuads * 4 * 32, null, GLES20.GL_DYNAMIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ebo[0])
        val ib = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        ib.put(idx); ib.flip()
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, idx.size * 2, ib, GLES20.GL_STATIC_DRAW)

        GLES30.glEnableVertexAttribArray(0); GLES30.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 32, 0)
        GLES30.glEnableVertexAttribArray(1); GLES30.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 32, 8)
        GLES30.glEnableVertexAttribArray(2); GLES30.glVertexAttribPointer(2, 4, GLES20.GL_FLOAT, false, 32, 16)
        GLES30.glBindVertexArray(0)
    }

    fun setProgram(prog: Int) {
        program = prog
        uProj = GLES20.glGetUniformLocation(prog, "uProj")
        uTex = GLES20.glGetUniformLocation(prog, "uTex")
    }

    fun begin(screenW: Int, screenH: Int, premultiplied: Boolean = true) {
        proj = orthoTopLeft(screenW.toFloat(), screenH.toFloat())
        quadCount = 0; currentTex = -1
        if (program != 0) {
            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix4fv(uProj, 1, false, proj, 0)
            GLES20.glUniform1i(uTex, 0)
        }
        GlState.depthTest(false)
        GlState.depthWrite(false)
        GlState.blend(if (premultiplied) BlendMode.PREMUL else BlendMode.ALPHA)
        GlState.cull(false)
    }

    fun end() { flush() }

    fun draw(tex: Int, x: Float, y: Float, w: Float, h: Float,
             uv: UvRect, color: Int = -1, rotationDeg: Float = 0f,
             pivotX: Float = 0.5f, pivotY: Float = 0.5f) {
        if (tex != currentTex) { flush(); currentTex = tex }
        if (quadCount >= maxQuads) flush()

        val a = ((color ushr 24) and 0xFF) / 255f
        val r = ((color ushr 16) and 0xFF) / 255f
        val g = ((color ushr 8) and 0xFF) / 255f
        val b = (color and 0xFF) / 255f

        if (rotationDeg != 0f) {
            val rad = Math.toRadians(rotationDeg.toDouble())
            val cs = Math.cos(rad).toFloat(); val sn = Math.sin(rad).toFloat()
            val px = x + w * pivotX; val py = y + h * pivotY
            fun rotX(rx: Float, ry: Float): Float {
                val dx = rx - px; val dy = ry - py
                return px + dx * cs - dy * sn
            }
            fun rotY(rx: Float, ry: Float): Float {
                val dx = rx - px; val dy = ry - py
                return py + dx * sn + dy * cs
            }
            putQuad(rotX(x, y), rotY(x, y), rotX(x + w, y), rotY(x + w, y),
                    rotX(x + w, y + h), rotY(x + w, y + h), rotX(x, y + h), rotY(x, y + h),
                    uv, r, g, b, a)
            return
        }
        putQuad(x, y, x + w, y, x + w, y + h, x, y + h, uv, r, g, b, a)
    }

    /** 九宫格：border 用源图素给，角不拉伸 */
    fun drawNine(tex: Int, x: Float, y: Float, w: Float, h: Float, uv: UvRect,
                 left: Float, right: Float, top: Float, bottom: Float, color: Int = -1) {
        val l = left.coerceIn(0f, uv.wPx.toFloat())
        val r = right.coerceIn(0f, uv.wPx.toFloat())
        val t = top.coerceIn(0f, uv.hPx.toFloat())
        val b = bottom.coerceIn(0f, uv.hPx.toFloat())

        var sx = 1f; var sy = 1f
        if (l + r > w) sx = w / (l + r)
        if (t + b > h) sy = h / (t + b)

        val du = if (uv.wPx > 0) (uv.u1 - uv.u0) / uv.wPx else 0f
        val dv = if (uv.hPx > 0) (uv.v1 - uv.v0) / uv.hPx else 0f

        val dxs = floatArrayOf(x, x + l * sx, x + w - r * sx, x + w)
        val dys = floatArrayOf(y, y + t * sy, y + h - b * sy, y + h)
        val uxs = floatArrayOf(uv.u0, uv.u0 + du * l, uv.u1 - du * r, uv.u1)
        val vys = floatArrayOf(uv.v0, uv.v0 + dv * t, uv.v1 - dv * b, uv.v1)

        for (row in 0 until 3) for (col in 0 until 3) {
            val wq = dxs[col + 1] - dxs[col]
            val hq = dys[row + 1] - dys[row]
            if (wq <= 0f || hq <= 0f) continue
            drawRegion(tex, dxs[col], dys[row], wq, hq,
                UvRect(uxs[col], vys[row], uxs[col + 1], vys[row + 1]), color)
        }
    }

    private fun drawRegion(tex: Int, x: Float, y: Float, w: Float, h: Float, uv: UvRect, color: Int) {
        val a = ((color ushr 24) and 0xFF) / 255f
        val r = ((color ushr 16) and 0xFF) / 255f
        val g = ((color ushr 8) and 0xFF) / 255f
        val b = (color and 0xFF) / 255f
        putQuad(x, y, x + w, y, x + w, y + h, x, y + h, uv, r, g, b, a)
    }

    private fun putQuad(x0: Float, y0: Float, x1: Float, y1: Float,
                        x2: Float, y2: Float, x3: Float, y3: Float,
                        uv: UvRect, r: Float, g: Float, b: Float, a: Float) {
        if (quadCount >= maxQuads) flush()
        var o = quadCount * 32
        val f = vbuf
        fun v(px: Float, py: Float, u: Float, vv: Float) {
            f[o] = px; f[o + 1] = py; f[o + 2] = u; f[o + 3] = vv
            f[o + 4] = r; f[o + 5] = g; f[o + 6] = b; f[o + 7] = a
            o += 8
        }
        v(x0, y0, uv.u0, uv.v0)
        v(x1, y1, uv.u1, uv.v0)
        v(x2, y2, uv.u1, uv.v1)
        v(x3, y3, uv.u0, uv.v1)
        quadCount++
    }

    private fun flush() {
        if (quadCount == 0) return
        if (currentTex != 0 && currentTex != -1 && program != 0) {
            staging.clear()
            staging.asFloatBuffer().put(vbuf, 0, quadCount * 32)
            staging.position(0); staging.limit(quadCount * 128)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo[0])
            GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, 0, quadCount * 128, staging)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currentTex)
            GLES30.glBindVertexArray(vao[0])
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, quadCount * 6, GLES20.GL_UNSIGNED_SHORT, 0)
            GLES30.glBindVertexArray(0)
        }
        quadCount = 0
    }

    private fun orthoTopLeft(w: Float, h: Float) = FloatArray(16).also { m ->
        m[0] = 2f / w; m[5] = -2f / h; m[10] = 1f
        m[12] = -1f;   m[13] = 1f;     m[15] = 1f
    }
}
