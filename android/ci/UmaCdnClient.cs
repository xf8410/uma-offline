// UmaCdnClient.cs — 客户端：从 GitHub release（或任意静态站）拉取混淆后的资源卷，
// 解密并还原原始 assetbundle 目录树。与 fetch_batch_cdn.py 的算法一一对应。
//
// 依赖：仅 .NET 标准库（无外部包）。
using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Tasks;

public static class UmaCdnClient
{
    // 必须与服务端 SECRET 完全一致
    const string Secret = "uma-local-cdn-default";

    // ---------- 名称派生（对应 python derive_name） ----------
    public static string DeriveName(string logical)
    {
        using var h = new HMACSHA256(Encoding.UTF8.GetBytes(Secret));
        var mac = h.ComputeHash(Encoding.UTF8.GetBytes(logical));
        var take = new byte[10];
        Array.Copy(mac, take, 10);
        return Base32(take).TrimEnd('=').ToLowerInvariant();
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

    // ---------- AES-256-CBC 解密（对应 python aes_key_iv + dec） ----------
    public static byte[] Decrypt(byte[] cipher, string logical)
    {
        using var sha = SHA256.Create();
        var key = sha.ComputeHash(Encoding.UTF8.GetBytes(Secret + "|k|" + logical));
        using var sha2 = SHA256.Create();
        var all = sha2.ComputeHash(Encoding.UTF8.GetBytes(Secret + "|iv|" + logical));
        var iv = new byte[16];
        Array.Copy(all, iv, 16);

        using var aes = Aes.Create();
        aes.Key = key; aes.IV = iv;
        aes.Mode = CipherMode.CBC; aes.Padding = PaddingMode.PKCS7;
        using var dec = aes.CreateDecryptor();
        return dec.TransformFinalBlock(cipher, 0, cipher.Length);
    }

    // ---------- 极简 tar 解包（ustar，仅普通文件） ----------
    public static void ExtractTar(byte[] tar, string outDir)
    {
        int p = 0;
        while (p + 512 <= tar.Length)
        {
            var name = Encoding.ASCII.GetString(tar, p, 100).TrimEnd('\0');
            if (string.IsNullOrEmpty(name)) break;
            var sizeStr = Encoding.ASCII.GetString(tar, p + 124, 12).Trim('\0', ' ');
            long size = string.IsNullOrEmpty(sizeStr) ? 0 : Convert.ToInt64(sizeStr, 8);
            var prefix = Encoding.ASCII.GetString(tar, p + 345, 155).TrimEnd('\0');
            var full = string.IsNullOrEmpty(prefix) ? name : prefix + "/" + name;
            var type = (char)tar[p + 156];
            p += 512;
            if (type == '0' || type == '\0')
            {
                var dest = Path.Combine(outDir, full.Replace('/', Path.DirectorySeparatorChar));
                Directory.CreateDirectory(Path.GetDirectoryName(dest));
                using var fs = File.Create(dest);
                fs.Write(tar, p, (int)size);
            }
            p += (int)((size + 511) / 512 * 512);
        }
    }

    // ---------- 主入口：拉一个 release 的全部卷并还原 ----------
    public static async Task PullAsync(
        string repo, string tag, string outDir,
        Action<string> log = null, string secretOverride = null)
    {
        log ??= _ => { };
        Directory.CreateDirectory(outDir);

        using var http = new HttpClient();
        http.DefaultRequestHeaders.UserAgent.ParseAdd("UmaCdnClient/1.0");

        // index.json 直接从 release 直链取
        var idxUrl = $"https://github.com/{repo}/releases/download/{tag}/index.json";
        var idxJson = await http.GetStringAsync(idxUrl);
        log($"index: {idxJson.Length} bytes");

        // 极简 JSON 解析（避免引入 Newtonsoft）：找 "name" / "logical" 对
        var vols = ParseVolumes(idxJson);
        log($"volumes: {vols.Count}");

        int total = 0;
        foreach (var (assetName, logical) in vols)
        {
            var url = $"https://github.com/{repo}/releases/download/{tag}/{assetName}";
            var cipher = await http.GetByteArrayAsync(url);
            var plain = Decrypt(cipher, logical);
            ExtractTar(plain, outDir);
            total++;
            log($"  {logical} <- {assetName} ({cipher.Length / 1048576.0:F1} MiB)");
        }
        log($"done: {total} volumes restored -> {outDir}");
    }

    // 从 index.json 中提取 (assetName, logical)
    static List<(string, string)> ParseVolumes(string json)
    {
        var list = new List<(string, string)>();
        int i = 0;
        while ((i = json.IndexOf("\"name\"", i)) >= 0)
        {
            var vS = json.IndexOf('"', json.IndexOf(':', i) + 1) + 1;
            var vE = json.IndexOf('"', vS);
            var name = json.Substring(vS, vE - vS);
            var lKey = json.IndexOf("\"logical\"", vE);
            if (lKey < 0) break;
            var lS = json.IndexOf('"', json.IndexOf(':', lKey) + 1) + 1;
            var lE = json.IndexOf('"', lS);
            var logical = json.Substring(lS, lE - lS);
            if (name.EndsWith(".dat")) list.Add((name, logical));
            i = lE;
        }
        return list;
    }
}
