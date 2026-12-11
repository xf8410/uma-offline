// UmaAssetResolver.cs — 资源索引层（两种模式）
//
//  模式 A（推荐，配合 CDN 解包）：LoadFromDirectory(bundleRoot)
//     直接扫描本地已解包的 bundle，建立 "路径 -> 绝对文件" 映射。
//     这是 App 运行时的主路径——资源已经从伪装 CDN 下载并解包，不需要 hash。
//
//  模式 B（兼容旧流程）：Load(manifestJsonPath)
//     manifest 形如 {"files":[{"path":"...","hash":"...","size":123}]}，用于
//     校验下载完整性或从官方 CDN 按 hash 直接取。
using System;
using System.Collections.Generic;
using System.IO;
using UnityEngine;

namespace UmaMeta.Assets
{
    [Serializable]
    public class UmaManifestEntry
    {
        public string path;
        public string hash;
        public long size;
    }

    [Serializable]
    public class UmaManifestRoot
    {
        public UmaManifestEntry[] files;
    }

    /// <summary>
    /// 资源索引：路径 → 本地文件 / hash / CDN URL。
    /// 同名条目保留第一个（不同 category 可能重名）。
    /// </summary>
    public static class UmaAssetResolver
    {
        private const string CdnPrefix =
            "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Android/assetbundles/";

        static readonly Dictionary<string, UmaManifestEntry> ByPath =
            new Dictionary<string, UmaManifestEntry>(StringComparer.Ordinal);

        /// <summary>路径 → 本地绝对路径（LoadFromDirectory 填充）</summary>
        static readonly Dictionary<string, string> LocalByPath =
            new Dictionary<string, string>(StringComparer.Ordinal);

        public static int EntryCount => ByPath.Count + LocalByPath.Count;
        public static int LocalCount => LocalByPath.Count;

        // ---------------- 模式 A：扫描本地目录 ----------------
        /// <summary>
        /// 扫描 bundleRoot 下所有文件，建立 "相对路径 → 绝对路径" 索引。
        /// 返回收录的文件数。
        /// </summary>
        public static int LoadFromDirectory(string bundleRoot)
        {
            LocalByPath.Clear();
            if (string.IsNullOrEmpty(bundleRoot) || !Directory.Exists(bundleRoot))
            {
                Debug.LogWarning("[UmaAssetResolver] 目录不存在: " + bundleRoot);
                return 0;
            }

            int n = 0;
            var rootFull = Path.GetFullPath(bundleRoot);
            var sep = Path.DirectorySeparatorChar;
            foreach (var file in Directory.GetFiles(bundleRoot, "*", SearchOption.AllDirectories))
            {
                var full = Path.GetFullPath(file);
                var rel = full.StartsWith(rootFull) ? full.Substring(rootFull.Length).TrimStart(sep) : full;
                rel = rel.Replace(sep, '/');
                if (!LocalByPath.ContainsKey(rel)) { LocalByPath[rel] = full; n++; }
            }
            Debug.Log($"[UmaAssetResolver] 本地索引 {n} 个文件 @ {bundleRoot}");
            return n;
        }

        // ---------------- 模式 B：读 JSON manifest ----------------
        public static int Load(string manifestJsonPath)
        {
            if (!File.Exists(manifestJsonPath))
            {
                Debug.LogWarning("[UmaAssetResolver] manifest 不存在: " + manifestJsonPath);
                return -1;
            }
            return LoadFromJson(File.ReadAllText(manifestJsonPath));
        }

        public static int LoadFromJson(string json)
        {
            if (string.IsNullOrEmpty(json)) return -1;
            UmaManifestRoot root;
            try { root = JsonUtility.FromJson<UmaManifestRoot>(json); }
            catch (Exception e)
            {
                Debug.LogError("[UmaAssetResolver] JSON 解析失败: " + e.Message);
                return -1;
            }
            if (root?.files == null) return -1;

            ByPath.Clear();
            int skip = 0;
            foreach (var e in root.files)
            {
                if (e == null || string.IsNullOrEmpty(e.path) || string.IsNullOrEmpty(e.hash)) { skip++; continue; }
                if (!ByPath.ContainsKey(e.path)) ByPath[e.path] = e;
            }
            Debug.Log($"[UmaAssetResolver] manifest 载入 {ByPath.Count} 条（跳过 {skip}）");
            return ByPath.Count;
        }

        // ---------------- 查询 ----------------
        public static string HashOf(string assetPath)
        {
            if (ByPath.TryGetValue(assetPath, out var e)) return e.hash;
            return null;
        }

        /// <summary>本地绝对路径：先查扫描索引，再查 BundleRoot 拼接。</summary>
        public static string LocalPathOf(string assetPath)
        {
            if (string.IsNullOrEmpty(assetPath)) return null;
            if (Path.IsPathRooted(assetPath) && File.Exists(assetPath)) return assetPath;
            if (LocalByPath.TryGetValue(assetPath, out var p)) return p;
            var guess = UmaBundleLoader.ResolvePath(assetPath);
            return File.Exists(guess) ? guess : null;
        }

        /// <summary>是否存在（本地优先，其次 manifest）</summary>
        public static bool Exists(string assetPath)
        {
            if (LocalPathOf(assetPath) != null) return true;
            return ByPath.ContainsKey(assetPath);
        }

        /// <summary>加载前的最终路径解析：本地文件 → hash 分片，都没有返回 null。</summary>
        public static string BundleLocalPathOf(string assetPath)
        {
            var local = LocalPathOf(assetPath);
            if (!string.IsNullOrEmpty(local)) return local;

            var hash = HashOf(assetPath);
            if (string.IsNullOrEmpty(hash)) return null;
            var dir = Path.Combine(UmaBundleLoader.BundleRoot, hash.Substring(0, 2));
            var p = Path.Combine(dir, hash);
            return File.Exists(p) ? p : null;
        }

        public static string CdnUrlOf(string assetPath)
        {
            var hash = HashOf(assetPath);
            if (string.IsNullOrEmpty(hash) || hash.Length < 2) return null;
            return CdnPrefix + hash.Substring(0, 2) + "/" + hash;
        }

        /// <summary>校验：文件存在且（若已知 size）长度一致。</summary>
        public static bool Verify(string assetPath, out string localPath)
        {
            localPath = BundleLocalPathOf(assetPath);
            if (string.IsNullOrEmpty(localPath)) return false;
            if (ByPath.TryGetValue(assetPath, out var e) && e.size > 0)
            {
                var len = new FileInfo(localPath).Length;
                if (len != e.size)
                {
                    Debug.LogWarning($"[UmaAssetResolver] 大小不符 {assetPath}: {len} != {e.size}");
                    return false;
                }
            }
            return true;
        }

        public static void Clear()
        {
            ByPath.Clear();
            LocalByPath.Clear();
        }
    }
}
