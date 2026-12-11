# Unity 工程搭建（uma 单机版）

> 目标：Unity 2022.3.62f3 工程，不内置资源，启动时从伪装 CDN 下载。

## 1. 建工程

```
Unity Hub → New Project → 3D (Built-in Render Pipeline)
Unity 版本：2022.3.62f3（与官方一致，shader 才匹配）
```

## 2. 放入脚本（5 个文件）

从本仓库 `unity/` 拷到 `Assets/Scripts/`：

| 文件 | 作用 |
|---|---|
| `Bootstrap.cs` | 自举入口：登录界面 + 资源检查（无需手动建场景） |
| `UmaCdnClient.cs` | CDN 桥梁：HMAC 算名 + AES 解密 + tar 解包 |
| `UmaBundleLoader.cs` | XOR 解密 + AssetBundle.LoadFromMemory（若资源已解 XOR 则跳过） |
| `UmaAssetResolver.cs` | manifest 索引：路径 → hash/本地文件 |
| `UmaCharacterLoader.cs` | body + head 拼装 + MergeBone |

**注意**：CDN 流水线已在服务端剥掉 XOR，所以 `UmaBundleLoader.Decrypt` 对新资源**不需要**再解一次。保留它是为了兼容直接从官方 CDN 下的原始 bundle。

## 3. 播放器设置

```
Player Settings:
  Package Name: com.uma.offline
  Minimum API: 26 (Android 8.0)
  Target API: 34
  Scripting Backend: IL2CPP
  Target Architectures: ARM64
  Color Space: Linear
  Graphics APIs: Vulkan 优先，其次 OpenGLES3
  Orientation: Portrait（登录界面竖屏），进大厅后切 Landscape
```

## 4. 首次启动流程

```
Bootstrap.Start()
  ├─ 建 Canvas + 登录界面（TAP TO START 闪烁）
  └─ 检查 Application.persistentDataPath/uma/bundles 是否存在
       ├─ 不存在 → 显示"点击下载资源"
       └─ 点击 → UmaCdnClient.Sync("android-ui-v1") → 进度条
              → 完成后再 Sync("android-chara-v1") → ...
```

**不内置资源**：APK 里只有代码，资源全在运行时下载。

## 5. 资源批次（按需下载）

| tag | 内容 | 体积 | 必需 |
|---|---|---|---|
| `android-ui-v1` | shader + atlas + home + single | 0.21 GiB | ✅ 必需 |
| `android-chara-v1` | chara + uianimation | 1.37 GiB | ✅ 必需 |
| `android-card-v1` | supportcard + story | 4.42 GiB | 可选 |
| `android-misc-v1` | bg/outgame/lipsync/race/live/gacha | 2.64 GiB | 可选 |
| `android-3dcutt-v1` | _3d_cutt | 7.7 GiB | 可选 |
| `android-movie-v1` | movie | 6.3 GiB | 可选 |
| `android-sound-*` | sound 各批 | 38 GiB | 可选 |

**最小可玩**：`android-ui-v1` + `android-chara-v1` = 1.58 GiB

## 6. 伪装 CDN（可选，自己出包时用）

如果要把资源重新发布到自己的仓库：

```bash
# 在 GitHub Actions 里跑（workflow: cdn-prep）
categories=shader+chara tag=cdn-mine-v1
```

产出：随机名 `.dat` + `index.json`，客户端用同一 SECRET 解密。

**SECRET 必须一致**（默认 `uma-local-cdn-default`，生产要改）。

## 7. 构建 APK

```
File → Build Settings → Android → Build (APK)
```

或命令行：
```bash
Unity -quit -batchmode -projectPath . -buildTarget Android \
      -executeMethod Builder.BuildAPK
```

## 8. 已知限制

- **USM 视频**（登录前动画）：格式特殊，自动化解码失败，需 PC 工具（VGMToolbox）或 CriWare 插件；当前登录界面用静态背景 + 代码文字
- **A2U Flash UI**：官方 UI 用 AnimateToUnity 渲染，方案见 `notes/a2u_solution.md`（建议先烘焙静态图）
- **CySpring 物理**：发丝/裙摆，Android 上可退化到简化版
