package com.uma.offline

import android.content.Intent
import android.os.Bundle
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

/**
 * 首启引导：检查资源 → 缺则从伪装 CDN 下载 → 进 Unity。
 *
 * 屏幕上一直显示日志，出问题能看到卡在哪。
 */
class BootActivity : AppCompatActivity() {

    companion object {
        private val REQUIRED = listOf(
            "android-ui-v1",
            "android-chara-v1",
            "android-3dcutt-v1",
        )
    }

    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var bar: ProgressBar
    private val logLines = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UmaLog.init(this)
        UmaLog.i("BootActivity.onCreate")

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(32, 64, 32, 32)
            setBackgroundColor(0xFF101418.toInt())
        }
        status = TextView(this).apply {
            text = "检查资源…"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
        }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
        }
        logView = TextView(this).apply {
            setTextColor(0xFF00FF88.toInt())
            textSize = 9f
            setPadding(0, 24, 0, 0)
        }
        val scroll = ScrollView(this).apply { addView(logView) }

        root.addView(status)
        root.addView(bar)
        root.addView(scroll, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        UmaLog.setListener { line ->
            runOnUiThread {
                synchronized(logLines) {
                    logLines.addLast(line)
                    while (logLines.size > 60) logLines.removeFirst()
                    logView.text = logLines.joinToString("\n")
                    scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                }
            }
        }

        val cdn = CdnBridge(this)
        lifecycleScope.launch {
            try {
                val missing = REQUIRED.filter { !hasTag(cdn.bundleDir, it) }
                UmaLog.i("需要下载的包: ${missing.joinToString()}")
                if (missing.isEmpty()) {
                    UmaLog.i("资源已齐全，直接进 Unity")
                    enterUnity()
                    return@launch
                }

                var idx = 0
                for (tag in missing) {
                    idx++
                    val label = "[$idx/${missing.size}] $tag"
                    UmaLog.i("开始 $label")
                    cdn.sync(tag) { p ->
                        runOnUiThread {
                            status.text = "$label ${p.done}/${p.total}  ${p.bytes / 1048576} MiB"
                            bar.progress = if (p.total > 0) p.done * 100 / p.total else 0
                        }
                        if (p.done == p.total) UmaLog.i("$tag 完成: ${p.current}")
                    }
                    File(cdn.bundleDir, ".tag_$tag").writeText("1")
                    UmaLog.i("$tag 标记完成, 当前文件数=" + cdn.fileCount())
                    UmaLog.i("$label 结束")
                }
                runOnUiThread { status.text = "下载完成，启动引擎…"; bar.progress = 100 }
                UmaLog.i("全部包下载完成")
                enterUnity()
            } catch (t: Throwable) {
                UmaLog.e("下载流程异常", t)
                runOnUiThread { status.text = "下载失败: ${t.message}" }
            }
        }
    }

    private fun hasTag(dir: File, tag: String): Boolean {
        // 标记 + 至少有几百个文件才算装了（防止半包被当成完整）
        val marker = File(dir, ".tag_$tag")
        if (!marker.exists()) return false
        val n = dir.walkTopDown().count { it.isFile }
        return n > 100
    }

    private fun enterUnity() {
        UmaLog.i("跳转 MainActivity")
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
