// UmaCdnClient.kt — App 与伪装 CDN 之间的桥梁（Android / Kotlin，无第三方依赖）
//
// 设计要点：
//  * CDN 上的卷名是 HMAC 派生的随机串，客户端用同一 SECRET 算出，不存映射表；
//  * 卷内容 = AES-256-CBC(tar(明文 AssetBundle))，下载后先解密再解包；
//  * 每卷下载完立刻落盘并记录到 state.json，断点续传只补缺失的卷；
//  * 解密后的 bundle 已经是明文 UnityFS（传输层 XOR 已在服务端剥掉）。
package com.uma.offline.cdn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class UmaCdnClient(
    private val context: Context,
    private val repo: String = "xf8410/uma-offline",
    private val secret: String = "uma-local-cdn-default",
    private val rootDir: File = File(context.filesDir, "uma"),
) {
    private val bundleDir = File(rootDir, "bundles")
    private val volDir = File(rootDir, "vols")
    private val stateFile = File(rootDir, "state.json")

    data class Volume(
        val name: String,      // CDN 上的随机文件名，例如 7fg5ukpxedvdccwd.dat
        val logical: String,   // 派生用的逻辑名，例如 shader-0001
        val category: String,
        val files: List<String>,
        val cipherSize: Long,
    )

    data class Progress(val done: Int, val total: Int, val bytes: Long, val current: String)

    /** tag -> 已完成的卷集合，用于断点续传 */
    private fun loadState(): MutableMap<String, MutableSet<String>> {
        val out = mutableMapOf<String, MutableSet<String>>()
        if (!stateFile.exists()) return out
        runCatching {
            val j = JSONObject(stateFile.readText())
            for (tag in j.keys()) {
                val arr = j.getJSONArray(tag)
                val set = mutableSetOf<String>()
                for (i in 0 until arr.length()) set += arr.getString(i)
                out[tag] = set
            }
        }
        return out
    }

    private fun saveState(state: Map<String, Set<String>>) {
        rootDir.mkdirs()
        val j = JSONObject()
        for ((tag, set) in state) {
            val arr = JSONArray()
            set.forEach { arr.put(it) }
            j.put(tag, arr)
        }
        stateFile.writeText(j.toString())
    }

    // ---------- 名称派生（必须与服务端 fetch_cdn_prep.py 完全一致） ----------
    fun deriveName(logical: String): String {
        val mac = MessageDigest.getInstance("SHA-256")
        // HMAC-SHA256(secret, logical)
        val block = 64
        var key = secret.toByteArray()
        if (key.size > block) key = MessageDigest.getInstance("SHA-256").digest(key)
        val padded = ByteArray(block)
        System.arraycopy(key, 0, padded, 0, key.size)
        val inner = MessageDigest.getInstance("SHA-256")
        inner.update(ByteArray(block) { (padded[it].toInt() xor 0x36).toByte() })
        inner.update(logical.toByteArray())
        val innerHash = inner.digest()
        val outer = MessageDigest.getInstance("SHA-256")
        outer.update(ByteArray(block) { (padded[it].toInt() xor 0x5c).toByte() })
        outer.update(innerHash)
        val macBytes = outer.digest().copyOf(10)
        return base32Lower(macBytes)
    }

    private fun base32Lower(data: ByteArray): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
        val sb = StringBuilder()
        var bits = 0
        var value = 0
        for (b in data) {
            value = (value shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                sb.append(alphabet[(value ushr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(alphabet[(value shl (5 - bits)) and 31])
        return sb.toString()
    }

    // ---------- AES-256-CBC 解密 ----------
    fun decrypt(blob: ByteArray, logical: String): ByteArray {
        val key = sha256("$secret|k|$logical")
        val iv = sha256("$secret|iv|$logical").copyOf(16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(blob)
    }

    private fun sha256(s: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

    // ---------- 极简 ustar 解包 ----------
    fun extractTar(tar: ByteArray, destDir: File): Int {
        destDir.mkdirs()
        var p = 0
        var count = 0
        while (p + 512 <= tar.size) {
            val nameEnd = run {
                var i = p
                while (i < p + 100 && tar[i].toInt() != 0) i++
                i
            }
            val name = String(tar, p, nameEnd - p, Charsets.UTF_8)
            if (name.isEmpty()) break
            val sizeStr = String(tar, p + 124, 12, Charsets.US_ASCII).trim { it == '\u0000' || it == ' ' }
            val size = if (sizeStr.isEmpty()) 0L else sizeStr.toLong(8)
            val type = tar[p + 156].toInt().toChar()
            val dataStart = p + 512
            if ((type == '0' || type == '\u0000') && size > 0) {
                val out = File(destDir, name)
                out.parentFile?.mkdirs()
                FileOutputStream(out).use { it.write(tar, dataStart, size.toInt()) }
                count++
            }
            p = dataStart + ((size + 511) / 512 * 512).toInt()
        }
        return count
    }

    // ---------- 网络 ----------
    private fun httpGet(url: String, out: File?, onChunk: ((Long) -> Unit)? = null): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000
        conn.readTimeout = 60000
        conn.setRequestProperty("User-Agent", "UmaOffline/1.0")
        conn.instanceFollowRedirects = true
        try {
            if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode} for $url")
            val total = conn.contentLengthLong
            if (out != null) {
                conn.inputStream.use { input ->
                    FileOutputStream(out).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        var read: Int
                        var acc = 0L
                        while (input.read(buf).also { read = it } > 0) {
                            fos.write(buf, 0, read)
                            acc += read
                            onChunk?.invoke(if (total > 0) total else acc)
                        }
                    }
                }
                return ByteArray(0)
            }
            val bos = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                var read: Int
                while (input.read(buf).also { read = it } > 0) bos.write(buf, 0, read)
            }
            return bos.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    /** 拉某个 release 的 index.json 并列出卷 */
    fun fetchIndex(tag: String): List<Volume> {
        val api = "https://api.github.com/repos/$repo/releases/tags/$tag"
        val meta = String(httpGet(api, null), Charsets.UTF_8)
        val assets = JSONObject(meta).getJSONArray("assets")
        var indexUrl: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name") == "index.json") indexUrl = a.getString("browser_download_url")
        }
        val url = indexUrl ?: throw RuntimeException("release $tag 没有 index.json")
        val idx = JSONObject(String(httpGet(url, null), Charsets.UTF_8))
        val vols = idx.getJSONArray("volumes")
        val out = ArrayList<Volume>(vols.length())
        for (i in 0 until vols.length()) {
            val v = vols.getJSONObject(i)
            val files = ArrayList<String>()
            val fa = v.optJSONArray("files")
            if (fa != null) for (k in 0 until fa.length()) files.add(fa.getString(k))
            out.add(
                Volume(
                    name = v.getString("name"),
                    logical = v.getString("logical"),
                    category = v.optString("category", ""),
                    files = files,
                    cipherSize = v.optLong("cipher", 0),
                )
            )
        }
        return out
    }

    /**
     * 下载 + 解密 + 解包一个 release 的全部卷。
     * 已完成的卷记在 state.json，重复调用只补缺的。
     */
    fun sync(tag: String, onProgress: (Progress) -> Unit = {}): Int {
        val volumes = fetchIndex(tag)
        val state = loadState()
        val done = state.getOrPut(tag) { mutableSetOf() }
        var totalFiles = 0
        val bytes = AtomicLong(0)
        var i = 0
        for (v in volumes) {
            i++
            if (v.logical in done) {
                onProgress(Progress(i, volumes.size, bytes.get(), "${v.logical} 已完成"))
                continue
            }
            volDir.mkdirs()
            val tmp = File(volDir, "${v.logical}.part")
            val url = "https://github.com/$repo/releases/download/$tag/${v.name}"
            httpGet(url, tmp) { soFar -> bytes.addAndGet(0) }
            val blob = tmp.readBytes()
            tmp.delete()
            val plain = decrypt(blob, v.logical)
            totalFiles += extractTar(plain, bundleDir)
            done += v.logical
            saveState(state)
            onProgress(Progress(i, volumes.size, bytes.addAndGet(blob.size.toLong()), v.logical))
        }
        return totalFiles
    }

    /** 本地是否已有可用的 bundle */
    fun hasBundle(relativePath: String): Boolean = File(bundleDir, relativePath).exists()

    fun bundlePath(relativePath: String): File = File(bundleDir, relativePath)

    fun localBytes(): Long = bundleDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun clearAll() {
        rootDir.deleteRecursively()
        rootDir.mkdirs()
    }
}
