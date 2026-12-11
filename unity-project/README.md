# uma-offline Unity 工程

> 这是**可直接打开**的工程骨架：解压后用 Unity Hub 添加即可，无需手动搭场景。

## 三步开跑

1. **装 Unity**：Unity Hub 里装 `2022.3.62f3`（与官方一致，shader 才匹配）
2. **加工程**：Unity Hub → Add → 选本目录 → 打开（首次会生成 Library，等几分钟）
3. **按 Play**：Bootstrap 会自动创建登录界面（`RuntimeInitializeOnLoadMethod` 自举）

## 首次运行会发生什么

```
登录界面出现（TAP TO START 闪烁）
  ↓ 点屏幕
检查 Application.persistentDataPath/uma/bundles
  ├─ 有资源 → 直接进大厅
  └─ 没资源 → 显示进度条，从伪装 CDN 下载
       ├─ android-ui-v1      (0.21 GiB: shader/atlas/home/single)
       └─ android-chara-v1   (1.37 GiB: chara/uianimation)
  ↓ 下载完成
进入大厅：加载 shader → 拼装角色 → 环绕相机
```

**最小可玩 = 1.58 GiB**。要卡面/剧情/背景再下 `android-card-v1` / `android-misc-v1`。

## 脚本

| 文件 | 作用 |
|---|---|
| `Bootstrap.cs` | 登录界面 + 资源检查 + CDN 下载 + 进大厅（自举，无场景依赖） |
| `UmaCdnClient.cs` | HMAC 算卷名 → 下载 → AES 解密 → tar 解包 |
| `UmaBundleLoader.cs` | AssetBundle 加载（自动判断要不要解 XOR） |
| `UmaAssetResolver.cs` | 资源索引（扫描本地目录 / 读 JSON manifest 两种模式） |
| `UmaCharacterLoader.cs` | body + head 拼装 + MergeBone 骨架合并 |
| `LobbyController.cs` | 大厅：shader 常驻 + 角色 + 环绕相机 |

## 玩家设置（首次打开后手动设）

```
Player Settings:
  Package Name: com.uma.offline
  Minimum API Level: 26
  Target API Level: 34
  Scripting Backend: IL2CPP
  Target Architectures: ARM64
  Graphics APIs: Vulkan → OpenGLES3
  Color Space: Linear
```

## 资源从哪来

从仓库 release 下载（伪装 CDN：随机卷名 + AES 加密）：

| tag | 内容 | 体积 |
|---|---|---|
| `android-ui-v1` | shader/atlas/home/single | 0.21 GiB |
| `android-chara-v1` | chara/uianimation | 1.37 GiB |
| `android-card-v1` | supportcard/story | 4.42 GiB |
| `android-misc-v1` | bg/outgame/lipsync/race/live/gacha | 2.64 GiB |
| `android-movie-v1` | 视频 | 6.19 GiB |
| `android-sound-*` | 音频（多批） | ~38 GiB |
| `android-prologue-v1` | 启动动画 30 段 | 0.17 GiB |

下载到 `Application.persistentDataPath/uma/bundles/`。

## 常见问题

**Q: 角色显示粉色/无材质？**
A: shader bundle 没加载。检查 `LobbyController.LoadResidentShaders()` 找到的路径，或把 `android-ui-v1` 里那个 `shader` 文件确认下载到位。

**Q: 下载卡住？**
A: 已下载的卷会写 `.done` 标记在 `uma/vols/`，重进只补缺的。

**Q: 想换成自己的 CDN？**
A: 改 `UmaCdnClient` 构造函数里的 `repo` 和 `secret`，服务端用 `android/ci/fetch_cdn_prep.py` 生成同样协议的资源。

**Q: 登录前那段动画呢？**
A: 官方是 CriWare USM 视频，解码需要 PC 工具（VGMToolbox）或 CriWare 插件。当前用代码文字替代，格式细节见 `notes/usm_findings.md`。
