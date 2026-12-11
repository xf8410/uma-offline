// UmaCdnClient.cs — Unity 端的 CDN 桥梁（与 Kotlin 版 / Python 服务端协议一致）
//
// 协议：
//   卷名   = Base32(HMAC-SHA256(SECRET, "cat-NNNN")[:10]).lower() + ".dat"
//   卷内容 = AES-256-CBC(tar(明文 AssetBundle))
//   key    = SHA256(SECRET + "|k|" + logical)
//   iv     = SHA256(SECRET + "|iv|" + logical)[:16]
//
// 用法（协程）：
//   StartCoroutine(new UmaCdnClient(repo, secret, root).Sync("android-ui-v1", p => Debug.Log(p)));
using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Tasks;
using UnityEngine;

public class UmaCdnClient
{
    readonly string _repo;
    readonly byte[] _secret;
    readonly string _root;
    static readonly HttpClient Http = new HttpClient();

    public UmaCdnClient(string repo = "xf8410/uma-offline",
                        string secret = "uma-local-cdn-default",
                        string root = null)
    {
        _repo = repo;
        _secret = Encoding.UTF8.GetBytes(secret);
        _root = root ?? Path.Combine(Application.persistentDataPath, "uma");
    }

    [Serializable] public class Volume { public string name; public string logical; public string category; public string[] files; public long cipher; }
    [Serializable] class Index { public string platform; public string[] categories; public Volume[] volumes; }

    public struct Progress
    {
        public int done, total;
        public long bytes;
        public string current;
        public override string ToString() => $"{done}/{total} {current} {bytes / 1048576}MiB";
    }

    // ---------- 名称派生 ----------
    public string DeriveName(string logical)
    {
        using (var hmac = new HMACSHA256(_secret))
        {
            var mac = hmac.ComputeHash(Encoding.UTF8.GetBytes(logical));
            var take = new byte[10];
            Array.Copy(mac, take, 10);
            return Base32(take).ToLowerInvariant();
        }
    }

    static string Base32(byte[] data)
    {
        const string A = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        var sb = new StringBuilder();
        int bits = 0, val = 0;
        foreach (var b in data)
        {
            val = (val << 8) | b; bits += 8;
            while (bits >= 5) { sb.Append(A[(val >> (bits - 5)) & 31]); bits -= 5; }
        }
        if (bits > 0) sb.Append(A[(val << (5 - bits)) & 31]);
        return sb.ToString();
    }

    // ---------- AES-256-CBC 解密 ----------
    public byte[] Decrypt(byte[] blob, string logical)
    {
        using var sha = SHA256.Create();
        var key = sha.ComputeHash(Concat(_secret, Encoding.UTF8.GetBytes("|k|" + logical)));
        using var sha2 = SHA256.Create();
        var all = sha2.ComputeHash(Concat(_secret, Encoding.UTF8.GetBytes("|iv|" + logical)));
        var iv = new byte[16];
        Array.Copy(all, iv, 16);

        using var aes = Aes.Create();
        aes.Key = key; aes.IV = iv;
        aes.Mode = CipherMode.CBC; aes.Padding = PaddingMode.PKCS7;
        using var dec = aes.CreateDecryptor();
        return dec.TransformFinalBlock(blob, 0, blob.Length);
    }

    static byte[] Concat(byte[] a, byte[] b)
    {
        var r = new byte[a.Length + b.Length];
        Buffer.BlockCopy(a, 0, r, 0, a.Length);
        Buffer.BlockCopy(b, 0, r, a.Length, b.Length);
        return r;
    }

    // ---------- ustar 解包 ----------
    public int ExtractTar(byte[] tar, string destDir)
    {
        Directory.CreateDirectory(destDir);
        int p = 0, count = 0;
        while (p + 512 <= tar.Length)
        {
            int nameEnd = p;
            while (nameEnd < p + 100 && tar[nameEnd] != 0) nameEnd++;
            var name = Encoding.UTF8.GetString(tar, p, nameEnd - p);
            if (string.IsNullOrEmpty(name)) break;

            var sizeStr = Encoding.ASCII.GetString(tar, p + 124, 12).Trim('\0', ' ');
            long size = string.IsNullOrEmpty(sizeStr) ? 0 : Convert.ToInt64(sizeStr, 8);
            var type = (char)tar[p + 156];
            int dataStart = p + 512;

            if ((type == '0' || type == '\0') && size > 0)
            {
                var outPath = Path.Combine(destDir, name.Replace('/', Path.DirectorySeparatorChar));
                Directory.CreateDirectory(Path.GetDirectoryName(outPath));
                using (var fs = File.Create(outPath))
                    fs.Write(tar, dataStart, (int)size);
                count++;
            }
            p = dataStart + (int)((size + 511) / 512 * 512);
        }
        return count;
    }

    // ---------- 下载 ----------
    async Task<byte[]> GetAsync(string url)
    {
        using var resp = await Http.GetAsync(url);
        resp.EnsureSuccessStatusCode();
        return await resp.Content.ReadAsByteArrayAsync();
    }

    public async Task<List<Volume>> FetchIndexAsync(string tag)
    {
        var meta = await GetAsync($"https://api.github.com/repos/{_repo}/releases/tags/{tag}");
        var metaJson = Encoding.UTF8.GetString(meta);
        string indexUrl = null;
        int at = 0;
        while ((at = metaJson.IndexOf("\"browser_download_url\"", at)) >= 0)
        {
            int q1 = metaJson.IndexOf('"', metaJson.IndexOf(':', at) + 1) + 1;
            int q2 = metaJson.IndexOf('"', q1);
            var url = metaJson.Substring(q1, q2 - q1);
            if (url.EndsWith("index.json")) { indexUrl = url; break; }
            at = q2;
        }
        if (indexUrl == null) throw new Exception($"release {tag} 没有 index.json");

        var idxBytes = await GetAsync(indexUrl);
        var idx = JsonUtility.FromJson<Index>(Encoding.UTF8.GetString(idxBytes));
        return new List<Volume>(idx.volumes ?? Array.Empty<Volume>());
    }

    /// <summary>同步一个 release：只补缺失的卷，进度回调。</summary>
    public IEnumerator Sync(string tag, Action<Progress> onProgress = null, Action<int> onDone = null)
    {
        var bundleDir = Path.Combine(_root, "bundles");
        var volDir = Path.Combine(_root, "vols");
        Directory.CreateDirectory(bundleDir);
        Directory.CreateDirectory(volDir);

        var task = FetchIndexAsync(tag);
        while (!task.IsCompleted) yield return null;
        if (task.IsFaulted) { Debug.LogError("[UmaCdn] index: " + task.Exception?.GetBaseException().Message); yield break; }
        var volumes = task.Result;

        int done = 0, total = volumes.Count, fileCount = 0;
        long bytes = 0;

        foreach (var v in volumes)
        {
            var marker = Path.Combine(volDir, v.logical + ".done");
            if (File.Exists(marker))
            {
                done++;
                onProgress?.Invoke(new Progress { done = done, total = total, bytes = bytes, current = v.logical + " (已缓存)" });
                continue;
            }

            var url = $"https://github.com/{_repo}/releases/download/{tag}/{v.name}";
            var dl = GetAsync(url);
            while (!dl.IsCompleted) yield return null;
            if (dl.IsFaulted)
            {
                Debug.LogWarning($"[UmaCdn] {v.logical}: {dl.Exception?.GetBaseException().Message}");
                continue;
            }
            var blob = dl.Result;
            bytes += blob.Length;

            byte[] plain;
            try { plain = Decrypt(blob, v.logical); }
            catch (Exception e) { Debug.LogError($"[UmaCdn] 解密失败 {v.logical}: {e.Message}"); continue; }

            fileCount += ExtractTar(plain, bundleDir);
            File.WriteAllText(marker, DateTime.UtcNow.ToString("o"));
            done++;
            onProgress?.Invoke(new Progress { done = done, total = total, bytes = bytes, current = v.logical });
        }

        onDone?.Invoke(fileCount);
        Debug.Log($"[UmaCdn] {tag} 完成：{done}/{total} 卷，{fileCount} 个文件");
    }

    public string BundleRoot => Path.Combine(_root, "bundles");
}
