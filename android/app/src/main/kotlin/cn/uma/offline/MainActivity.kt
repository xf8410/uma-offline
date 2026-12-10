package cn.uma.offline

import android.app.Activity
import android.opengl.GLSurfaceView
import android.os.Bundle
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 最小原生渲染验证：
 *   读取 assets 里的官方 ASTC 压缩块（fmt=50 → ASTC 6x6，未做任何解码/转换）
 *   直接 glCompressedTexImage2D 上传给 GPU，画一个全屏四边形。
 * 目的：证明「官方 ASTC 贴图零解码、零重采样」这条路在真机上成立。
 */
class MainActivity : Activity() {
    private lateinit var view: GLSurfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = GLSurfaceView(this)
        view.setEGLContextClientVersion(2)
        view.setRenderer(Renderer())
        setContentView(view)
    }

    override fun onResume() { super.onResume(); view.onResume() }
    override fun onPause() { super.onPause(); view.onPause() }

    inner class Renderer : GLSurfaceView.Renderer {
        private var prog = 0
        private var tex = 0
        private var quad: FloatBuffer? = null
        private var info = ""

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            prog = buildProgram(VS, FS)
            quad = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f))
                position(0)
            }
            tex = uploadAstc("cheek.astc")
        }

        private fun uploadAstc(name: String): Int {
            val bytes = assets.open(name).readBytes()
            val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { position(0) }
            val COMPRESSED_RGBA_ASTC_6x6_KHR = 0x93B7
            GLES20.glCompressedTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, COMPRESSED_RGBA_ASTC_6x6_KHR, 256, 256, 0, bytes.size, buf
            )
            val err = GLES20.glGetError()
            info = "ASTC ${bytes.size}B upload err=0x${Integer.toHexString(err)}"
            android.util.Log.i("uma", info)
            return ids[0]
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { GLES20.glViewport(0, 0, w, h) }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClearColor(0.12f, 0.10f, 0.15f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(prog)
            val aPos = GLES20.glGetAttribLocation(prog, "aPos")
            val aUv = GLES20.glGetAttribLocation(prog, "aUv")
            quad!!.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            quad!!.position(2)
            GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aUv)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val v = compile(GLES20.GL_VERTEX_SHADER, vs)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            return p
        }
        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s); return s
        }
    }

    companion object {
        const val VS = """
            attribute vec2 aPos; attribute vec2 aUv; varying vec2 vUv;
            void main(){ vUv=aUv; gl_Position=vec4(aPos,0.0,1.0); }"""
        const val FS = """
            precision mediump float; varying vec2 vUv; uniform sampler2D uTex;
            void main(){ gl_FragColor=texture2D(uTex,vUv); }"""
    }
}
