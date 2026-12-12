package com.umameta.engine.gfx

import android.opengl.GLES20
import android.opengl.GLES30

enum class BlendMode { NONE, ALPHA, PREMUL, ADD }

data class RasterState(
    val depthTest: Boolean = true,
    val depthWrite: Boolean = true,
    val cull: Boolean = true,
    val doubleSided: Boolean = false
)

class Material(
    val program: Int,
    val binder: MaterialBinder,
    val blend: BlendMode = BlendMode.NONE,
    val raster: RasterState = RasterState(),
    val stencilRef: Int = NO_STENCIL,
    val name: String = ""
) {
    val id: Int = nextId++
    companion object {
        const val NO_STENCIL = 0
        private var nextId = 1
    }
}

interface GpuMesh {
    val vertexCount: Int
    val indexCount: Int
    val index32: Boolean
    fun draw()
}

interface MaterialBinder {
    fun bind(material: Material, item: RenderItem)
}

/**
 * GL 状态缓存机。所有 GL 状态只从这里改。
 * 外部代码动过 GL 后必须 invalidate()。
 */
object GlState {
    private var depthTest = -1
    private var depthWrite = -1
    private var blendMode = -1
    private var cull = -1
    private var frontFace = -1
    private var stencilOn = -1
    private var stencilFunc = -1
    private var colorMask = -1

    var stateChanges = 0
        private set

    fun beginFrame() { invalidate(); stateChanges = 0 }

    fun invalidate() {
        depthTest = -1; depthWrite = -1; blendMode = -1; cull = -1
        frontFace = -1; stencilOn = -1; stencilFunc = -1; colorMask = -1
    }

    fun depthTest(on: Boolean) {
        val v = if (on) 1 else 0
        if (depthTest == v) return
        if (on) GLES20.glEnable(GLES20.GL_DEPTH_TEST) else GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        depthTest = v; stateChanges++
    }

    fun depthWrite(on: Boolean) {
        val v = if (on) 1 else 0
        if (depthWrite == v) return
        GLES20.glDepthMask(on); depthWrite = v; stateChanges++
    }

    fun blend(mode: BlendMode) {
        val v = mode.ordinal
        if (blendMode == v) return
        when (mode) {
            BlendMode.NONE -> GLES20.glDisable(GLES20.GL_BLEND)
            BlendMode.ALPHA -> {
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            }
            BlendMode.PREMUL -> {
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            }
            BlendMode.ADD -> {
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE)
            }
        }
        blendMode = v; stateChanges++
    }

    fun cull(on: Boolean) {
        val v = if (on) 1 else 0
        if (cull == v) return
        if (on) GLES20.glEnable(GLES20.GL_CULL_FACE) else GLES20.glDisable(GLES20.GL_CULL_FACE)
        cull = v; stateChanges++
    }

    /** Unity 资产是 CW 正面，全程只调一次 */
    fun frontFaceCw() {
        if (frontFace == 1) return
        GLES20.glFrontFace(GLES20.GL_CW); frontFace = 1; stateChanges++
    }

    fun cullFront(on: Boolean) {
        cull(on)
        if (on) GLES20.glCullFace(GLES20.GL_FRONT) else GLES20.glCullFace(GLES20.GL_BACK)
    }

    fun colorMaskWrite(on: Boolean) {
        val v = if (on) 1 else 0
        if (colorMask == v) return
        GLES20.glColorMask(on, on, on, on); colorMask = v; stateChanges++
    }

    fun stencilTest(on: Boolean) {
        val v = if (on) 1 else 0
        if (stencilOn == v) return
        if (on) GLES20.glEnable(GLES20.GL_STENCIL_TEST) else GLES20.glDisable(GLES20.GL_STENCIL_TEST)
        stencilOn = v; stateChanges++
    }

    fun stencilFunc(func: Int, ref: Int, mask: Int) {
        val key = func * 100003 + ref
        if (stencilFunc == key) return
        GLES20.glStencilFunc(func, ref, mask); stencilFunc = key; stateChanges++
    }

    fun stencilOp(sfail: Int, dpfail: Int, dppass: Int) {
        GLES20.glStencilOp(sfail, dpfail, dppass); stateChanges++
    }

    fun stencilWriteMask(mask: Int) { GLES20.glStencilMask(mask) }
}

class RenderItem : Comparable<RenderItem> {
    companion object {
        const val Q_OPAQUE = 0
        const val Q_ALPHA_TEST = 1
        const val Q_TRANSPARENT = 2
    }

    var mesh: GpuMesh? = null
    var material: Material? = null
    var model: FloatArray = FloatArray(16)
    var normalMatrix: FloatArray = FloatArray(9)
    var skeleton: Any? = null
    var userData: Any? = null
    var queue: Int = Q_OPAQUE
    var viewDepth: Float = 0f
    internal var sortKey: Long = 0

    fun reset() {
        mesh = null; material = null; skeleton = null; userData = null
        queue = Q_OPAQUE; viewDepth = 0f; sortKey = 0
    }

    internal fun computeKey() {
        val d = (viewDepth.coerceIn(0f, 1f) * 65535f).toInt()
        val m = (((material?.program ?: 0) and 0xFF).toLong() shl 16) or
                ((material?.id ?: 0).toLong() and 0xFFFF)
        sortKey = when (queue) {
            Q_TRANSPARENT -> ((65535 - d).toLong() shl 48) or m
            else -> (m shl 32) or d.toLong()
        }
    }

    override fun compareTo(other: RenderItem): Int {
        if (queue != other.queue) return queue - other.queue
        return sortKey.compareTo(other.sortKey)
    }
}

class Pipeline {
    private val items = ArrayList<RenderItem>(512)
    private val pool = ArrayList<RenderItem>(512)

    data class Stats(
        var submitted: Int = 0, var drawCalls: Int = 0, var triangles: Int = 0,
        var materialSwitches: Int = 0, var stateChanges: Int = 0
    ) {
        override fun toString() = "draw=$drawCalls tri=$triangles item=$submitted " +
                "matSw=$materialSwitches state=$stateChanges"
    }

    var stats = Stats(); private set

    fun beginFrame() {
        stats = Stats(); items.clear(); GlState.beginFrame(); GlState.frontFaceCw()
    }

    fun obtain(): RenderItem {
        val it = if (pool.isEmpty()) RenderItem() else pool.removeAt(pool.size - 1)
        it.reset(); return it
    }

    fun submit(item: RenderItem) {
        item.computeKey(); items.add(item); stats.submitted++
    }

    fun flush() {
        if (items.isEmpty()) return
        items.sort()
        var lastMat = -1
        for (i in items.indices) {
            val it = items[i]
            val m = it.material ?: continue
            val mesh = it.mesh ?: continue

            val r = m.raster
            GlState.depthTest(r.depthTest)
            GlState.blend(m.blend)
            GlState.cull(r.cull && !r.doubleSided)
            // 透明队列强制不写深度
            GlState.depthWrite(if (it.queue == RenderItem.Q_TRANSPARENT) false else r.depthWrite)

            if (m.stencilRef != Material.NO_STENCIL) Stencil.useMask(m.stencilRef) else Stencil.disable()
            if (m.id != lastMat) { stats.materialSwitches++; lastMat = m.id }

            m.binder.bind(m, it)
            mesh.draw()
            stats.drawCalls++
            stats.triangles += mesh.indexCount / 3
            pool.add(it)
        }
        items.clear()
        stats.stateChanges = GlState.stateChanges
    }
}
