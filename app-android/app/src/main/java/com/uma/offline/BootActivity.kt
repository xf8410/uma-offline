package com.uma.offline

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

/**
 * 首启引导：
 *  1. 检查本地 bundle 是否齐全
 *  2. 不齐则从伪装 CDN 拉取（CdnBridge）
 *  3. 完成后跳 MainActivity 进 Unity
 */
class BootActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "UmaBoot"
        private val REQUIRED = listOf(
            "android-ui-v1",
            "android-chara-v1",
            "android-3dcutt-v1",
        )
    }

    private lateinit var status: TextView
    private lateinit var bar: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply {
            text = "检查资源…"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
        }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(status)
        root.addView(bar)
        setContentView(root)

        val cdn = CdnBridge(this)
        lifecycleScope.launch {
            val missing = REQUIRED.filter { !hasBundles(cdn.bundleDir, it) }
            if (missing.isEmpty()) {
                Log.i(TAG, "资源齐全，直接进 Unity")
                enterUnity()
                return@launch
            }

            status.text = "开始下载 ${missing.size} 个资源包…"
            var idx = 0
            for (tag in missing) {
                idx++
                val label = "[$idx/${missing.size}] $tag"
                cdn.sync(tag) { p ->
                    runOnUiThread {
                        status.text = "$label ${p.done}/${p.total}  ${p.bytes / 1048576}MiB"
                        bar.progress = if (p.total > 0) p.done * 100 / p.total else 0
                    }
                }
            }
            runOnUiThread {
                status.text = "下载完成，启动引擎…"
                bar.progress = 100
            }
            enterUnity()
        }
    }

    private fun hasBundles(dir: File, tag: String): Boolean {
        // 简化判断：bundle 目录里有对应分类的任意文件
        val marker = File(dir, ".tag_$tag")
        if (marker.exists()) return true
        val any = dir.listFiles()?.isNotEmpty() == true
        return any
    }

    private fun enterUnity() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
