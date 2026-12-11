# uma 单机版 — 完整交接文档

> 生成于 2026-12-11 17:00。用户睡觉期间自主推进的成果汇总。

## 一、项目现状

**目标**：赛马娘（Uma Musume）Android 单机版，1:1 复刻，不内置资源，走自建伪装 CDN。

**技术路线**：Unity 2022.3.62f3 + 官方 AssetBundle 直读 + 伪装 CDN。

## 二、已完成（可直接用）

### 1. 资源（42.40 GiB / 2673 assets）

| release | 内容 | 体积 |
|---|---|---|
| `android-sound-l1-v1` | 音频 l（1000 卷上限） | 13.85 GiB |
| `android-sound-c-v1` | 音频 c | 8.45 GiB |
| `android-movie-v1` | 视频 | 6.19 GiB |
| `android-card-v1` | 卡面 + 剧情 | 4.42 GiB |
| `android-sound-b-v1` | BGM | 4.29 GiB |
| `android-misc-v1` | bg/outgame/lipsync/race/live/gacha | 2.64 GiB |
| `android-chara-v1` | 角色 + UI 动画 | 1.37 GiB |
| `assets-ui-v1` | iOS UI 切片 | 0.78 GiB |
| `android-ui-v1` | shader/atlas/home/single | 0.21 GiB |
| `android-prologue-v1` | 启动视频 30 段 | 0.17 GiB |

**还在跑**：`android-sound-l3-v1`（补 l 的剩余 ~6.3 GiB）、`android-sound-v1`（v/s/j 约 4.9 GiB）

### 2. Unity 工程（可直接打开）

```
https://github.com/xf8410/uma-offline/releases/download/unity-project-latest/uma-unity-project.zip
```

解压 → Unity Hub Add → Play。6 个脚本：

| 文件 | 作用 |
|---|---|
| `Bootstrap.cs` | 登录界面 + 资源检查 + CDN 下载 + 进大厅 |
| `UmaCdnClient.cs` | HMAC 算卷名 → 下载 → AES → tar 解包 |
| `UmaBundleLoader.cs` | bundle 加载（自动判断是否需解 XOR） |
| `UmaAssetResolver.cs` | 索引（扫本地目录 / 读 JSON 两种模式） |
| `UmaCharacterLoader.cs` | body+head 拼装 + MergeBone |
| `LobbyController.cs` | 大厅：shader 常驻 + 角色 + 环绕相机 |

### 3. 伪装 CDN（已端到端验证）

```
卷名 = Base32(HMAC-SHA256(SECRET,"cat-NNNN")[:10]).lower() + ".dat"
内容 = AES-256-CBC(SECRET派生key/iv, tar(明文bundle))
```

验证记录：`7fg5ukpxedvdccwd.dat`（8.61 MB）→ 客户端算出同名 → AES 解密 → tar → `shader`（9,028,440 B，头 `UnityFS 2022.3.62f2`）。

工具：
- 服务端：`android/ci/fetch_cdn_prep.py` + `.github/workflows/cdn_prep.yml`
- 客户端：`cdn/UmaCdnClient.cs`（Unity）、`cdn/UmaCdnClient.kt`（Android）

### 4. 工具链（android/ci/）

| 脚本 | 作用 |
|---|---|
| `fetch_batch.py` | 下载 + 切卷 + 上传（FILTER/DRY_RUN/Generic fallback） |
| `fetch_cdn_prep.py` | 伪装流水线（解XOR→AES→随机名→分卷） |
| `dump_assets.py` | 导出平台完整清单 |
| `inspect_master.py` | master.mdb 表结构（644 张表） |
| `usm_demux.py` | USM 解封装（缺最后一步） |

### 5. 实证文档（notes/）

- `usm_findings.md` — USM 格式完整实证（含 IDR 卡点定位）
- `a2u_solution.md` — A2U Flash UI 方案 + pivot 校准（`_uvSize×图集` 而非 `_size`）

## 三、已知问题

| 问题 | 状态 | 说明 |
|---|---|---|
| USM 视频解码 | ❌ 卡住 | 未加密但 IDR 帧缺 slice start code，自动化解不出；需 VGMToolbox 或 CriWare 插件 |
| A2U Flash UI | ⚠️ 未实装 | 方案已定（烘焙静态图 + 时间轴播放器），未写代码 |
| CySpring 物理 | ⚠️ 未实装 | 可退化到简化版 |
| sound/c 下载 | 🔄 卡在 CI | 45 分钟无进展，可能大文件重试 |
| shader 粉红风险 | ⚠️ 待验证 | Unity 里若材质粉红，检查 shader bundle 加载 |

## 四、下一步

1. **用户 PC 上**：下载 unity-project.zip → Unity 打开 → Play → 点屏幕下载资源（1.58 GiB 最小集）
2. **若角色粉红**：检查 `LobbyController.LoadResidentShaders()` 是否找到 shader bundle
3. **USM 视频**：PC 上用 VGMToolbox 转 mp4，或买 CriWare 插件
4. **A2U UI**：按 `a2u_solution.md` 的 B 路线（烘焙静态图）先做

## 五、关键常量

```
XOR BASE = [0x53,0x2B,0x46,0x31,0xE4,0xA7,0xB9,0x47,0x3E,0x7C,0xFB]  (前256字节明文)
CDN SECRET = "uma-local-cdn-default"（生产要改）
Manifest:  https://prd-storage-app-umamusume.akamaized.net/dl/resources/Manifest/
资源:      https://prd-storage-game-umamusume.akamaized.net/dl/resources/Android/assetbundles/
movie等:   https://prd-storage-game-umamusume.akamaized.net/dl/resources/Generic/
```
