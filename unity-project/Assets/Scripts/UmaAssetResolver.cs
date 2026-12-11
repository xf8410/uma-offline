// UmaAssetResolver.cs — manifest 索引层：资源逻辑路径 ↔ hash ↔ 本地路径
//
// manifest JSON 形态（BSV+LZ4 已在别层拆解）：
//   {"files":[{"path":"3d/chara/body/bdy1001_00/pfb_bdy1001_00","hash":"AB12...","size":12345}]}
// 用 JsonUtility，不引入 Newtonsoft（少一个 IL2CPP AOT 风险点）。
// XOR 不改变长度，所以 size 可直接与本地文件长度比对。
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

    public static class UmaAssetResolver
    {
        private const string CdnPrefix =
            "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Android/assetbundles/";

        private static readonly Dictionary<string, UmaManifestEntry> ByPath =
            new Dictionary<string, UmaManifestEntry>(StringComparer.Ordinal);

        public static int EntryCount { get { return ByPath.Count; } }

        public static int Load(string manifestJsonPath)
        {
            string json;
            try { json = File.ReadAllText(manifestJsonPath); }
            catch (Exception e)
            {
                Debug.LogError("[UmaAssetResolver] manifest 读取失败: " + manifestJsonPath + " -> " + e.Message);
                return -1;
            }
            return LoadFromJson(json);
        }

        public static int LoadFromJson(string json)
        {
            if (string.IsNullOrEmpty(json))
            {
                Debug.LogError("[UmaAssetResolver] manifest JSON 为空");
                return -1;
            }
            UmaManifestRoot root;
            try { root = JsonUtility.FromJson<UmaManifestRoot>(json); }
            catch (Exception e)
            {
                Debug.LogError("[UmaAssetResolver] manifest JSON 解析失败: " + e.Message);
                return -1;
            }
            if (root == null || root.files == null)
            {
                Debug.LogError("[UmaAssetResolver] manifest 结构不对，缺 files 数组");
                return -1;
            }
            ByPath.Clear();
            int skip = 0;
            for (int i = 0; i < root.files.Length; i++)
            {
                UmaManifestEntry e = root.files[i];
                if (e == null || string.IsNullOrEmpty(e.path) || string.IsNullOrEmpty(e.hash)) { skip++; continue; }
                if (!ByPath.ContainsKey(e.path)) ByPath[e.path] = e;
            }
            Debug.Log(string.Format("[UmaAssetResolver] manifest 载入: {0} 条（跳过 {1}）", ByPath.Count, skip));
            return ByPath.Count;
        }

        public static string HashOf(string assetPath)
        {
            UmaManifestEntry e;
            if (!TryGetEntry(assetPath, out e)) return null;
            return e.hash;
        }

        public static string LocalPathOf(string assetPath)
        {
            if (string.IsNullOrEmpty(assetPath))
            {
                Debug.LogError("[UmaAssetResolver] LocalPathOf: assetPath 为空");
                return null;
            }
            if (Path.IsPathRooted(assetPath)) return assetPath;
            return UmaBundleLoader.ResolvePath(assetPath);
        }

        /// <summary>hash 分片布局：&lt;root&gt;/&lt;hash[0..2]&gt;/&lt;hash&gt;</summary>
        public static string HashLocalPathOf(string hash)
        {
            if (string.IsNullOrEmpty(hash) || hash.Length < 2)
            {
                Debug.LogError("[UmaAssetResolver] HashLocalPathOf: hash 非法: " + hash);
                return null;
            }
            return Path.Combine(Path.Combine(UmaBundleLoader.BundleRoot, hash.Substring(0, 2)), hash);
        }

        /// <summary>先按原路径找，再按 hash 分片找。</summary>
        public static string BundleLocalPathOf(string assetPath)
        {
            string byPath = LocalPathOf(assetPath);
            if (!string.IsNullOrEmpty(byPath) && File.Exists(byPath)) return byPath;

            string hash = HashOf(assetPath);
            if (string.IsNullOrEmpty(hash)) return null;

            string byHash = HashLocalPathOf(hash);
            if (!string.IsNullOrEmpty(byHash) && File.Exists(byHash)) return byHash;

            Debug.LogError("[UmaAssetResolver] bundle 缺失: " + assetPath
                           + "\n  期望其一存在: " + byPath + " / " + byHash);
            return null;
        }

        public static string CdnUrlOf(string assetPath)
        {
            string hash = HashOf(assetPath);
            if (string.IsNullOrEmpty(hash) || hash.Length < 2) return null;
            return CdnPrefix + hash.Substring(0, 2) + "/" + hash;
        }

        public static bool TryGetEntry(string assetPath, out UmaManifestEntry entry)
        {
            entry = null;
            if (string.IsNullOrEmpty(assetPath))
            {
                Debug.LogError("[UmaAssetResolver] 查询路径为空");
                return false;
            }
            if (ByPath.TryGetValue(assetPath, out entry)) return true;
            Debug.LogError("[UmaAssetResolver] manifest 里没有这个资源: " + assetPath);
            return false;
        }

        /// <summary>加载前校验：存在 + 大小与 manifest 一致。</summary>
        public static bool Verify(string assetPath, out string localPath)
        {
            localPath = BundleLocalPathOf(assetPath);
            if (string.IsNullOrEmpty(localPath)) return false;

            UmaManifestEntry entry;
            if (!TryGetEntry(assetPath, out entry)) return false;

            FileInfo fi = new FileInfo(localPath);
            if (!fi.Exists)
            {
                Debug.LogError("[UmaAssetResolver] 资源缺失: " + localPath);
                return false;
            }
            if (entry.size > 0 && fi.Length != entry.size)
            {
                Debug.LogError(string.Format("[UmaAssetResolver] 大小不符: {0}\n  manifest={1}  实际={2}",
                    localPath, entry.size, fi.Length));
                return false;
            }
            return true;
        }

        public static void Clear() { ByPath.Clear(); }
    }
}
