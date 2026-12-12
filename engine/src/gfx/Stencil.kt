package com.umameta.engine.gfx

import android.opengl.GLES20

/**
 * A2U 遮罩：ref 以 interval 为步长分配，嵌套遮罩不互相踩。
 * 对应原版 AnRoot._stencilRefInterval。
 */
object StencilAllocator {
    var interval: Int = 8
        private set

    private var next = 1
    private val free = ArrayList<Int>()

    fun configure(v: Int) { interval = v.coerceAtLeast(2) }
    fun beginFrame() { next = 1; free.clear() }

    fun alloc(): Int {
        if (free.isNotEmpty()) return free.removeAt(free.size - 1)
        val ref = next
        next += interval
        require(next < 256) { "stencil ref 用尽: interval=$interval" }
        return ref
    }

    fun release(ref: Int) { if (ref in 1 until next) free.add(ref) }
}

object Stencil {
    private val stack = IntArray(32)
    private var depth = 0

    val nesting: Int get() = depth

    fun beginFrame(clear: Boolean = true) {
        depth = 0
        StencilAllocator.beginFrame()
        GlState.stencilTest(false)
        if (clear) {
            GLES20.glClearStencil(0)
            GLES20.glStencilMask(0xFF)
            GLES20.glClear(GLES20.GL_STENCIL_BUFFER_BIT)
        }
    }

    fun allocMask(): Int = StencilAllocator.alloc()

    fun pushMask(ref: Int) {
        require(depth < stack.size) { "stencil 嵌套超过 ${stack.size}" }
        stack[depth++] = ref
        GlState.stencilTest(true)
        GlState.colorMaskWrite(false)
        GlState.depthWrite(false)
        GlState.stencilWriteMask(0xFF)
        GlState.stencilFunc(GLES20.GL_ALWAYS, ref, 0xFF)
        GlState.stencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_REPLACE)
    }

    fun endMask() {
        GlState.colorMaskWrite(true)
        GlState.depthWrite(true)
    }

    fun useMask(ref: Int) {
        GlState.stencilTest(true)
        GlState.stencilFunc(GLES20.GL_EQUAL, ref, 0xFF)
        GlState.stencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_KEEP)
        GlState.stencilWriteMask(0x00)
    }

    fun disable() {
        GlState.stencilTest(false)
        GlState.stencilWriteMask(0xFF)
    }

    fun popMask() {
        StencilAllocator.release(stack[--depth])
        if (depth == 0) disable() else useMask(stack[depth - 1])
    }
}
