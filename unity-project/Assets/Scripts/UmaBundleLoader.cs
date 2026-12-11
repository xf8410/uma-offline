// UmaBundleLoader.cs — 官方 AssetBundle 解密与加载（带缓存）
//
// 官方 bundle: 前 256 字节明文(含 UnityFS 魔数)，从偏移 256 起与 11 字节 BASE 循环 XOR。
// 因此不能 LoadFromFile，必须读出内存 → 解密 → AssetBundle.LoadFromMemory。
using System;
using System.Collections.Generic;
using System.IO;
using UnityEngine;

namespace UmaMeta.Assets
{
    public static class UmaBundleLoader
    {
        public const int PlainHeaderSize = 0x100;

        // 索引从 i=256 起，256 % 11 == 3，即从密钥第 3 位开始，不是第 0 位。
        private static readonly byte[] XorBase = { 0x53, 0x2B, 0x46, 0x31, 0xE4, 0xA7, 0xB9, 0x47, 0x3E, 0x7C, 0xFB };

        private static readonly Dictionary<string, AssetBundle> Cache =
            new Dictionary<string, AssetBundle>(StringComparer.Ordinal);

        private static string _bundleRoot;

        /// <summary>
        /// true = 资源已经是明文（CDN 流水线在服务端剥过 XOR），跳过解密。
        /// 默认 false，兼容从官方 CDN 直接下的原始 bundle。
        /// </summary>
        public static bool SkipDecrypt = true;

        /// <summary>资源根目录，默认 persistentDataPath/assetbundles，可指向解包目录。</summary>
        public static string BundleRoot
        {
            get
            {
                if (string.IsNullOrEmpty(_bundleRoot))
                    _bundleRoot = Path.Combine(Application.persistentDataPath, "assetbundles");
                return _bundleRoot;
            }
            set { _bundleRoot = value; }
        }

        public static string ResolvePath(string relativePath)
        {
            if (string.IsNullOrEmpty(relativePath)) throw new ArgumentException("relativePath 为空");
            if (Path.IsPathRooted(relativePath)) return relativePath;
            return Path.Combine(BundleRoot, relativePath.Replace('/', Path.DirectorySeparatorChar));
        }

        /// <summary>原地 XOR 解密（前 256 字节保持明文）。返回同一个数组。</summary>
        public static byte[] Decrypt(byte[] raw)
        {
            if (raw == null) throw new ArgumentNullException("raw");
            if (raw.Length <= PlainHeaderSize) return raw;
            int keyLen = XorBase.Length;
            for (int i = PlainHeaderSize; i < raw.Length; i++)
                raw[i] ^= XorBase[i % keyLen];
            return raw;
        }

        public static byte[] ReadDecrypted(string path)
        {
            return Decrypt(File.ReadAllBytes(ResolvePath(path)));
        }

        /// <summary>读取 → 解密 → LoadFromMemory。不进缓存，正常流程用 LoadCached。</summary>
        public static AssetBundle Load(string path)
        {
            string full = ResolvePath(path);
            if (!File.Exists(full))
            {
                Debug.LogError("[UmaBundleLoader] bundle 不存在: " + full);
                return null;
            }
            byte[] raw;
            try { raw = File.ReadAllBytes(full); }
            catch (Exception e)
            {
                Debug.LogError("[UmaBundleLoader] 读取失败: " + full + " -> " + e.Message);
                return null;
            }
            byte[] plain = LooksDecrypted(raw) ? raw : Decrypt(raw);
            AssetBundle bundle = AssetBundle.LoadFromMemory(plain);
            if (bundle == null)
                Debug.LogError("[UmaBundleLoader] LoadFromMemory 失败（非法 UnityFS / 解密不完整 / 平台不匹配）: "
                               + full + " size=" + plain.Length);
            return bundle;
        }

        /// <summary>带缓存加载：同一路径只解密构建一次（重复 LoadFromMemory 内存会翻倍）。</summary>
        public static AssetBundle LoadCached(string path)
        {
            string full = ResolvePath(path);
            lock (Cache)
            {
                AssetBundle cached;
                if (Cache.TryGetValue(full, out cached))
                {
                    if (cached != null) return cached;   // Unity 伪 null：已 Unload
                    Cache.Remove(full);
                }
                AssetBundle bundle = Load(full);
                if (bundle != null) Cache[full] = bundle;
                return bundle;
            }
        }

        /// <summary>卸载：必须 Unload(false)，否则会销毁别的 bundle 正在共享的 Texture/Shader。</summary>
        public static void Unload(string path)
        {
            string full = ResolvePath(path);
            lock (Cache)
            {
                AssetBundle bundle;
                if (Cache.TryGetValue(full, out bundle))
                {
                    Cache.Remove(full);
                    if (bundle != null) bundle.Unload(false);
                }
            }
        }

        public static bool IsCached(string path)
        {
            string full = ResolvePath(path);
            lock (Cache)
            {
                AssetBundle b;
                return Cache.TryGetValue(full, out b) && b != null;
            }
        }

        public static void UnloadAll()
        {
            lock (Cache)
            {
                foreach (KeyValuePair<string, AssetBundle> kv in Cache)
                    if (kv.Value != null) kv.Value.Unload(false);
                Cache.Clear();
            }
        }
    }
}
