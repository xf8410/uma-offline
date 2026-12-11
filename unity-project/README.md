# uma-offline Unity 工程

## 用法

1. Unity Hub → Add → 选择本目录（版本选 2022.3.62f3，没有就装一个）
2. 首次打开会自动生成 Library / 其余 ProjectSettings
3. `Assets/Scripts/` 里已有全部脚本
4. 直接 Play：Bootstrap 用 `RuntimeInitializeOnLoadMethod` 自举，**不需要建场景**

## 脚本

| 文件 | 作用 |
|---|---|
| Bootstrap.cs | 登录界面 + 资源检查 + CDN 下载 + 进大厅 |
| UmaCdnClient.cs | HMAC 算卷名 + AES 解密 + tar 解包 |
| UmaBundleLoader.cs | AssetBundle 加载（含 XOR 兼容） |
| UmaAssetResolver.cs | manifest 索引 |
| UmaCharacterLoader.cs | 角色拼装 + MergeBone |
| LobbyController.cs | 大厅：shader 常驻 + 角色 + 环绕相机 |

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

## 资源

不内置。首次启动点屏幕会从伪装 CDN 下载：
- `android-ui-v1`（shader/atlas/home/single，0.21 GiB）
- `android-chara-v1`（chara/uianimation，1.37 GiB）

下载到 `Application.persistentDataPath/uma/bundles/`。
