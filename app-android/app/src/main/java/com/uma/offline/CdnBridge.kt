package com.uma.offline

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.crypto.Mac

/**
 * 与伪装 CDN 对接的桥梁。
 *
 * 协议（与 android/ci/fetch_cdn_prep.py 一致）：
 *   卷名 = Base32(HMAC-SHA256(SECRET, logical)[:10]).lower() + ".dat"
 *   内容 = AES-256-CBC(tar(明文资源))
 *   key  = SHA-256(SECRET + "|k|" + logical)
 *   iv   = SHA-256(SECRET + "|iv|" + logical)[:16]
 *
 * 也兼容旧的明文 tar（fetch_batch.py 产出，卷名形如 sound-part0001.tar）。
 */
class CdnBridge(
    private val ctx: Context,
    private val repo: String = "xf8410/uma-offline",
    private val secret: String = "uma-local-cdn-default",
) {
    companion object {
        private const val TAG = "UmaCdn"
        private const val B32 = "abcdefghijklmnopqrstuvwxyz234567"
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    val root: File = File(ctx.filesDir, "uma").apply { mkdirs() }
    val bundleDir: File = File(root, "bundles").apply { mkdirs() }
    val volDir: File = File(root, "vols").apply { mkdirs() }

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

    // ---------- AES-256-CBC ----------
    fun decrypt(blob: ByteArray, logical: String): ByteArray {
        val key = sha256("$secret|k|$logical")
        val iv = sha256("$secret|iv|$logical").copyOf(16)
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(blob)
    }

    private fun sha256(s: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

    // ---------- ustar 解包 ----------
    fun extractTar(tar: ByteArray, dest: File): Int {
        dest.mkdirs()
        var p = 0
        var n = 0
        while (p + 512 <= tar.size) {
            var e = p
            while (e < p + 100 && tar[e].toInt() != 0) e++
            val name = String(tar, p, e - p, Charsets.UTF_8)
            if (name.isEmpty()) break
            val sizeStr = String(tar, p + 124, 12, Charsets.US_ASCII)
                .trim { it == '\u0000' || it == ' ' }
            val size = if (sizeStr.isEmpty()) 0L else sizeStr.toLong(8)
            val type = tar[p + 156].toInt().toChar()
            val data = p + 512
            if ((type == '0' || type == '\u0000') && size > 0) {
                val out = File(dest, name)
                out.parentFile?.mkdirs()
                out.writeBytes(tar.copyOfRange(data, data + size.toInt()))
                n++
            }
            p = data + ((size + 511) / 512 * 512).toInt()
        }
        return n
    }

    // ---------- 网络 ----------
    private fun getBytes(url: String): ByteArray {
        val req = Request.Builder().url(url).header("User-Agent", "UmaOffline/0.1").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code} $url")
            return r.body?.bytes() ?: ByteArray(0)
        }
    }

    /** 读取 release 的 index.json；不存在则返回 null（旧版明文 tar 无 index）。 */
    private fun fetchIndex(tag: String): JSONObject? = runCatching {
        JSONObject(String(getBytes(
            "https://github.com/$repo/releases/download/$tag/index.json"
        ), Charsets.UTF_8))
    }.getOrNull()

    /** 列出 release 里的 .tar 卷名（没有 index 时用 GitHub API 兜底）。 */
    private fun listTarVolumes(tag: String): List<String> {
        val out = mutableListOf<String>()
        var page = 1
        while (page <= 12) {
            val body = String(getBytes(
                "https://api.github.com/repos/$repo/releases/tags/$tag/../assets"
            ), Charsets.UTF_8)
            // 简化处理：直接解析 name 字段
            val re = Regex("\"name\"\\s*:\\s*\"([^\"]+\\.tar)\"")
            val found = re.findAll(body).map { it.groupValues[1] }.toList()
            if (found.isEmpty()) break
            out += found
            page++
        }
        return out.distinct()
    }

    data class Progress(val done: Int, val total: Int, val bytes: Long, val current: String)

    /**
     * 同步一个 release：下载 → 解密 → 解 tar。
     * 已完成的卷用 .done 标记，支持断点续传。
     */
    suspend fun sync(tag: String, onProgress: (Progress) -> Unit = {}) = withContext(Dispatchers.IO) {
        val volumes = mutableListOf<Pair<String, String?>>() // name to logical(null = 明文)

        val idx = fetchIndex(tag)
        if (idx != null && idx.has("volumes")) {
            val arr = idx.getJSONArray("volumes")
            for (i in 0 until arr.length()) {
                val v = arr.getJSONObject(i)
                volumes += v.getString("name") to v.optString("logical", null)
            }
            Log.i(TAG, "$tag: index 给了 ${volumes.size} 卷（加密）")
        } else {
            val tars = listTarVolumes(tag)
            tars.forEach { volumes += it to null }
            Log.i(TAG, "$tag: 无 index，列出 ${volumes.size} 个明文 tar 卷")
        }
        if (volumes.isEmpty()) {
            Log.w(TAG, "$tag: 没有任何卷")
            return@withContext 0
        }

        var done = 0
        var totalBytes = 0L
        var files = 0

        for ((name, logical) in volumes) {
            val marker = File(volDir, "${logical ?: name}.done")
            if (marker.exists()) {
                done++
                onProgress(Progress(done, volumes.size, totalBytes, "$name (已缓存)"))
                continue
            }

            val url = "https://github.com/$repo/releases/download/$tag/$name"
            val blob = try {
                getBytes(url)
            } catch (t: Throwable) {
                Log.w(TAG, "跳过 $name: ${t.message}")
                continue
            }
            totalBytes += blob.size
            done++

            val plain = if (logical.isNullOrEmpty()) blob else runCatching {
                decrypt(blob, logical)
            }.getOrElse {
                Log.e(TAG, "解密失败 $logical: ${it.message}")
                null
            } ?: continue

            files += extractTar(plain, bundleDir)
            marker.writeText(System.currentTimeMillis().toString())
            onProgress(Progress(done, volumes.size, totalBytes, name))
        }

        Log.i(TAG, "$tag 完成：$done/${volumes.size} 卷，$files 个文件")
        files
    }
}
