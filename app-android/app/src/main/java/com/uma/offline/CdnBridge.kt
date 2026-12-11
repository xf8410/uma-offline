package com.uma.offline

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 伪装 CDN 桥梁（流式版）。
 *
 * 关键：全程不把整包读进内存。
 *   下载 → 临时文件（流式）
 *   解密 → CipherInputStream → 另一个临时文件
 *   解 tar → RandomAccessFile 按块拷贝
 *
 * 缓存与恢复：
 *   vols/<tag>/<name>.done      该卷已完成
 *   vols/<tag>/<name>.part      下载中的临时文件（崩溃后自动丢弃重下）
 */
class CdnBridge(
    private val ctx: Context,
    private val repo: String = "xf8410/uma-offline",
    private val secret: String = "uma-local-cdn-default",
) {
    companion object {
        private const val B32 = "abcdefghijklmnopqrstuvwxyz234567"
        private const val BUF = 128 * 1024
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    val root: File = File(ctx.filesDir, "uma").apply { mkdirs() }
    val bundleDir: File = File(root, "bundles").apply { mkdirs() }
    private val volRoot: File = File(root, "vols").apply { mkdirs() }

    // ---------- 名称派生 ----------
    fun deriveName(logical: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val digest = mac.doFinal(logical.toByteArray()).copyOf(10)
        return base32Lower(digest)
    }

    private fun base32Lower(data: ByteArray): String {
        val sb = StringBuilder()
        var bits = 0
        var value = 0
        for (b in data) {
            value = (value shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                sb.append(B32[(value ushr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(B32[(value shl (5 - bits)) and 31])
        return sb.toString()
    }

    private fun sha256(s: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

    // ---------- 流式下载 ----------
    private fun downloadTo(url: String, dst: File, onBytes: (Long) -> Unit = {}) {
        dst.parentFile?.mkdirs()
        val req = Request.Builder().url(url).header("User-Agent", "UmaOffline/0.5").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            val body = r.body ?: throw RuntimeException("空响应")
            val total = body.contentLength()
            var acc = 0L
            body.byteStream().use { input ->
                FileOutputStream(dst).buffered(BUF).use { out ->
                    val buf = ByteArray(BUF)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        acc += n
                        onBytes(if (total > 0) total else acc)
                    }
                }
            }
        }
    }

    // ---------- AES 解密（流式） ----------
    private fun decryptTo(src: File, dst: File, logical: String) {
        val key = sha256("$secret|k|$logical")
        val iv = sha256("$secret|iv|$logical").copyOf(16)
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        src.inputStream().buffered(BUF).use { fin ->
            CipherInputStream(fin, c).use { cin ->
                FileOutputStream(dst).buffered(BUF).use { out ->
                    cin.copyTo(out, BUF)
                }
            }
        }
    }

    // ---------- tar 解包（RandomAccessFile，按块拷） ----------
    private fun extractTar(tar: File, dest: File): Int {
        dest.mkdirs()
        var count = 0
        RandomAccessFile(tar, "r").use { raf ->
            val len = raf.length()
            var p = 0L
            val header = ByteArray(512)
            while (p + 512 <= len) {
                raf.seek(p)
                raf.readFully(header)
                var nameEnd = 0
                while (nameEnd < 100 && header[nameEnd].toInt() != 0) nameEnd++
                if (nameEnd == 0) break
                val name = String(header, 0, nameEnd, Charsets.UTF_8)

                val sizeStr = String(header, 124, 12, Charsets.US_ASCII)
                    .trim { it == '\u0000' || it == ' ' }
                val size = if (sizeStr.isEmpty()) 0L
                           else sizeStr.toLongOrNull(8) ?: 0L
                val type = header[156].toInt().toChar()
                val dataStart = p + 512

                if ((type == '0' || type == '\u0000') && size > 0 && size < len) {
                    val out = File(dest, name)
                    out.parentFile?.mkdirs()
                    raf.seek(dataStart)
                    FileOutputStream(out).buffered(BUF).use { o ->
                        var left = size
                        val buf = ByteArray(BUF)
                        while (left > 0) {
                            val want = minOf(left, BUF.toLong()).toInt()
                            val got = raf.read(buf, 0, want)
                            if (got <= 0) break
                            o.write(buf, 0, got)
                            left -= got
                        }
                    }
                    count++
                }
                p = dataStart + ((size + 511) / 512 * 512)
            }
        }
        return count
    }

    // ---------- release 元数据 ----------
    private fun getText(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", "UmaOffline/0.5").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    private fun fetchIndex(tag: String): JSONObject? = runCatching {
        JSONObject(getText("https://github.com/$repo/releases/download/$tag/index.json"))
    }.getOrNull()

    private fun listTarVolumes(tag: String): List<String> {
        val body = getText("https://api.github.com/repos/$repo/releases/tags/$tag")
        val re = Regex("\"name\"\\s*:\\s*\"([^\"]+\\.tar)\"")
        return re.findAll(body).map { it.groupValues[1] }.toList().distinct()
    }

    data class Progress(val done: Int, val total: Int, val bytes: Long, val current: String)

    /**
     * 同步一个 release。所有中间文件都落在 vols/<tag>/ 里，
     * 崩了重进只补没完成的部分。
     */
    suspend fun sync(tag: String, onProgress: (Progress) -> Unit = {}) = withContext(Dispatchers.IO) {
        val tagDir = File(volRoot, tag).apply { mkdirs() }

        val volumes = mutableListOf<Pair<String, String?>>()
        val idx = fetchIndex(tag)
        if (idx != null && idx.has("volumes")) {
            val arr = idx.getJSONArray("volumes")
            for (i in 0 until arr.length()) {
                val v = arr.getJSONObject(i)
                volumes += v.getString("name") to v.optString("logical", null)
            }
            UmaLog.i("$tag: index 给出 ${volumes.size} 卷（加密）")
        } else {
            val tars = listTarVolumes(tag)
            tars.forEach { volumes += it to null }
            UmaLog.i("$tag: 无 index，列出 ${volumes.size} 个明文 tar 卷")
        }
        if (volumes.isEmpty()) {
            UmaLog.w("$tag: 没有可用卷")
            return@withContext 0
        }

        var done = 0
        var totalBytes = 0L
        var files = 0

        for ((name, logical) in volumes) {
            val marker = File(tagDir, "$name.done")
            if (marker.exists()) {
                done++
                onProgress(Progress(done, volumes.size, totalBytes, "$name (已缓存)"))
                continue
            }

            val raw = File(tagDir, "$name.part")
            val plain = File(tagDir, "$name.plain")
            try {
                val url = "https://github.com/$repo/releases/download/$tag/$name"
                downloadTo(url, raw) { soFar ->
                    onProgress(Progress(done, volumes.size, totalBytes + soFar, name))
                }
                totalBytes += raw.length()

                val payload = if (logical.isNullOrEmpty()) raw else {
                    decryptTo(raw, plain, logical)
                    plain
                }
                files += extractTar(payload, bundleDir)

                marker.writeText("1")
                done++
                onProgress(Progress(done, volumes.size, totalBytes, name))
            } catch (t: Throwable) {
                UmaLog.e("卷 $name 失败", t)
            } finally {
                runCatching { raw.delete() }
                runCatching { plain.delete() }
            }
        }

        UmaLog.i("$tag 完成：$done/${volumes.size} 卷，$files 个文件")
        files
    }

    /** 已下载的文件数（用于界面显示） */
    fun fileCount(): Int =
        bundleDir.walkTopDown().count { it.isFile && it.length() > 0 }
}
