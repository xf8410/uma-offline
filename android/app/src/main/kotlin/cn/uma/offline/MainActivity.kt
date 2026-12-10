package cn.uma.offline

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 官方图集查看器（不依赖 GPU ASTC）：
 * 构建时用 texture2ddecoder 把 assets 里的 .astc 解成 .png，
 * 运行期直接 ImageView 显示，验证「官方美术能原样跑起来」。
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val names = assets.list("")?.filter { it.endsWith(".png") }?.sorted() ?: emptyList()
        val head = TextView(this)
        head.text = "assets/*.png: ${names.size} 个\n" + names.joinToString("\n")
        head.textSize = 11f
        col.addView(head)
        for (n in names) {
            val t = TextView(this); t.text = n; t.textSize = 11f; col.addView(t)
            val iv = ImageView(this)
            iv.setImageBitmap(assets.open(n).use { BitmapFactory.decodeStream(it) })
            iv.adjustViewBounds = true
            col.addView(iv, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(ScrollView(this).apply { addView(col) })
    }
}
