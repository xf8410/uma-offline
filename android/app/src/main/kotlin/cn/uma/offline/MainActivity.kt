package cn.uma.offline

import android.app.Activity
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class MainActivity : Activity() {
    private lateinit var view: GLSurfaceView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = GLSurfaceView(this)
        view.setEGLContextClientVersion(3)
        view.setRenderer(Renderer(this))
        val root = FrameLayout(this)
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        status = TextView(this)
        status.setTextColor(Color.WHITE)
        status.textSize = 10f
        status.setBackgroundColor(0x99000000.toInt())
        root.addView(status, FrameLayout.LayoutParams(-1, -2).apply { gravity = Gravity.TOP })
        setContentView(root)
    }
    fun setStatus(s: String) = runOnUiThread { status.text = s }
    override fun onResume() { super.onResume(); view.onResume() }
    override fun onPause() { super.onPause(); view.onPause() }

    class Renderer(val act: MainActivity) : GLSurfaceView.Renderer {
        private var prog = 0
        private var tex = 0
        private var fallback = 0
        private var vbo: FloatBuffer? = null
        private var count = 0
        private var log = ""

        private fun err(tag: String) {
            val e = GLES20.glGetError()
            if (e != 0) log += "$tag=0x${Integer.toHexString(e)} "
        }

        override fun onSurfaceCreated(gl: GL10?, cfg: EGLConfig?) {
            while (GLES20.glGetError() != 0) {}
            val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
            val mx = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, mx, 0)
            log += "GLES=${GLES20.glGetString(GLES20.GL_VERSION)?.take(22)} max=${mx[0]} astcExt=${ext.contains("ASTC")}\n"
            prog = build()
            tex = uploadAstc("statusbox.astc", 2048, 1024, 0x93B7)
            val cheek = uploadAstc("cheek.astc", 256, 256, 0x93B7)
            fallback = checker()
            buildQuads("statusbox.json")
            act.setStatus(log)
        }

        private fun uploadAstc(name: String, w: Int, h: Int, fmt: Int): Int {
            val bytes = act.assets.open(name).readBytes()
            val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { position(0) }
            val bx = (w + 5) / 6; val by = (h + 5) / 6
            log += "astc=${bytes.size} expect=${bx * by * 16} (${bx}x${by}) "
            while (GLES20.glGetError() != 0) {}
            GLES20.glCompressedTexImage2D(GLES20.GL_TEXTURE_2D, 0, fmt, w, h, 0, bytes.size, buf)
            err("astc[" + name + "]")
            log += "\n"
            return ids[0]
        }

        private fun checker(): Int {
            val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            val px = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
            for (i in 0 until 16) { px.put(if ((i / 4 + i % 4) % 2 == 0) 0xFF.toByte() else 0x40.toByte()); px.put(0x80.toByte()); px.put(0xC0.toByte()); px.put(0xFF.toByte()) }
            px.position(0)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 4, 4, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            err("chkErr")
            return ids[0]
        }

        private fun buildQuads(jsonName: String) {
            val js = JSONObject(act.assets.open(jsonName).bufferedReader().readText())
            val sw = js.getJSONObject("screen").getDouble("w")
            val sh = js.getJSONObject("screen").getDouble("h")
            val arr = js.getJSONArray("elements")
            val data = ArrayList<Float>()
            for (i in 0 until arr.length()) {
                val el = arr.getJSONObject(i)
                val size = el.getJSONObject("size"); val off = el.getJSONObject("offset")
                val uvS = el.getJSONObject("uvSize"); val uvO = el.getJSONObject("uvOffset")
                val w = size.getDouble("x"); val h = size.getDouble("y")
                val cx = off.getDouble("x"); val cy = off.getDouble("y")
                val x0 = cx - w / 2; val x1 = cx + w / 2
                val y0 = cy - h / 2; val y1 = cy + h / 2
                val u0 = uvO.getDouble("x"); val v0 = uvO.getDouble("y")
                val u1 = u0 + uvS.getDouble("x"); val v1 = v0 + uvS.getDouble("y")
                fun nx(px: Double) = (px / sw * 2.0 - 1.0).toFloat()
                fun ny(py: Double) = (1.0 - py / sh * 2.0).toFloat()
                val q = floatArrayOf(
                    nx(x0), ny(y0), u0.toFloat(), v0.toFloat(),
                    nx(x1), ny(y0), u1.toFloat(), v0.toFloat(),
                    nx(x0), ny(y1), u0.toFloat(), v1.toFloat(),
                    nx(x1), ny(y0), u1.toFloat(), v0.toFloat(),
                    nx(x1), ny(y1), u1.toFloat(), v1.toFloat(),
                    nx(x0), ny(y1), u0.toFloat(), v1.toFloat())
                q.forEach { data.add(it) }
            }
            count = (data.size / 4).toInt()
            vbo = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { for (f in data) put(f); position(0) }
            log += "quads=${arr.length()} verts=$count"
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { GLES20.glViewport(0, 0, w, h) }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClearColor(0.07f, 0.06f, 0.09f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUseProgram(prog)
            val aPos = GLES20.glGetAttribLocation(prog, "aPos")
            val aUv = GLES20.glGetAttribLocation(prog, "aUv")
            vbo!!.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vbo)
            GLES20.glEnableVertexAttribArray(aPos)
            vbo!!.position(2)
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, vbo)
            GLES20.glEnableVertexAttribArray(aUv)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, count)
            err("drawErr")
        }

        private fun build(): Int {
            val v = sh(GLES20.GL_VERTEX_SHADER, "attribute vec2 aPos; attribute vec2 aUv; varying vec2 vUv; void main(){ vUv=aUv; gl_Position=vec4(aPos,0.0,1.0); }")
            val f = sh(GLES20.GL_FRAGMENT_SHADER, "precision mediump float; varying vec2 vUv; uniform sampler2D uTex; void main(){ gl_FragColor=texture2D(uTex,vUv); }")
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val st = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
            val vs = IntArray(1); GLES20.glGetShaderiv(v, GLES20.GL_COMPILE_STATUS, vs, 0)
            val fs = IntArray(1); GLES20.glGetShaderiv(f, GLES20.GL_COMPILE_STATUS, fs, 0)
            log += "link=${st[0]} vs=${vs[0]} fs=${fs[0]}\n"
            return p
        }
        private fun sh(t: Int, s: String): Int {
            val x = GLES20.glCreateShader(t); GLES20.glShaderSource(x, s); GLES20.glCompileShader(x); return x
        }
    }
}
