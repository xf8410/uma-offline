# 赛马娘单机版 · 交接文档

> 最后更新：2026-12-13 01:00
> 逆向主文档：`reverse/REVERSE.md`（45+ 章）
> 本文件只写**结论、边界、下一步**，不重复技术细节。

---

## 一、这个项目是什么

目标是做一个**赛马娘单机版**：复用官方资源与引擎，自己实现服务端逻辑与 UI，让游戏在手机上离线可玩。

**当前技术路线**：复用官方 `.so` + 自研 Kotlin 宿主 + 自研资源解析。

---

## 二、已经做完的

### 2.1 资源（95%）

```
60.82 GiB 已下载完成
packs/full      25,771 个 bundle
packs/test01        72 个
packs/android        2 个
```

三个 Unity 版本混用：`2022.3.62f1`(10,039) / `.20f1`(7,990) / `.62f2`(7,742)。

### 2.2 自研解析工具链（8 个，全部零依赖）

| 工具 | 功能 | 验证规模 |
|---|---|---|
| `tools/lz4block.js` | LZ4 block 解码 | 45,004 块 |
| `tools/lz4dec.js` | LZ4 frame 解码 | master.mdb 44.2 MB |
| `tools/unityfs.js` | UnityFS 容器解析 | 25,771 bundle |
| `tools/scanall.js` | 批量容器扫描 | 25,771 |
| `tools/assetscan.js` | 批量资源提取 | 25,771 → 113,995 条 |
| `tools/paramscan.js` | 材质参数穷举 | 进行中 |
| `tools/sf.js` | SerializedFile 解析 | 复杂样本通，小样本变体未解 |
| `tools/q.js` / `umq.js` | master.mdb / 反汇编查询 | — |

### 2.3 资源清单（113,995 条）

```
依赖路径（archive:）  11,751
角色数据               4,454
UI 动画                1,259
3D 角色                  797
3D 环境                  369
UI                       116
演唱会                    25
```

### 2.4 动画资源（15,201 个）

```
3d/motion/training      3,590
3d/motion/cutin         2,813
3d/motion/set           1,579
3d/motion/mini          1,118
3d/motion/event           782
3d/motion/raceresult      718  ← 第一次胜利
3d/motion/outgame         478
3d/motion/campaign        318
3d/motion/live            203  ← 剧本结束
3d/motion/racemain         96
```

### 2.5 游戏机制逆向

| 层 | 完成度 | 核心结论 |
|---|---|---|
| 回合框架 | 100% | 78 回合 / 15 剧本 / 体力上限 100 / 心情系数 96~104% |
| 训练核心 | 90% | 五训练数值、失败率 5.07~5.48%、加成全在服务端 |
| 支援卡 | 80% | 22 种固有、词条 32+33/41、效果表结构 |
| 事件提示 | 35% | 表结构清楚，数值在服务端 |
| 比赛 | 40% | 三段协议、结算包结构 |
| 继承 | 40% | 因子表、继承点数、相性等级 |
| 祭典杯 | 90% | 11 张表、10 教诲、硬编码常量、关键节点 |

**核心结论**：客户端只做两件事——显示配置值、保存服务端结果。**所有 RNG、clamp、加成计算都在服务端。**

### 2.6 UI 复用（重要结论）

**A2U 运行时就在 `Plugins.dll`**：
```
Plugins/AnimateToUnity/   147 文件  60,734 行
基类：AnScriptableObject : ScriptableObject（Unity 原生）
```

**结论：UI 不需要重写，建 Unity 工程 + 引用 Plugins.dll + 加载原版 Prefab 即可。**

### 2.7 3D 资源

**动画是标准 Unity AnimationClip**，骨骼树完整可读：
```
Position/Hip/Thigh_L/Knee_L/Ankle_L/.../Toe_L
Position/Hip/UpBody_Ctrl/Waist/Spine/Chest/Neck/Head
```

**Shader 是编译后的字节码**，ShaderLab 源码不保留。角色 Shader 145 个，全部是 **Toon（赛璐璐）**。

---

## 三、⚠️ 错误结论清单（重要，避免重踩）

| # | 曾经的错误结论 | 实际 | 发现方式 |
|---|---|---|---|
| 1 | `master.mdb` 是英文区服 | **国服** | text_data 是简体中文 |
| 2 | `advice` 应译作「建议」 | **教诲** | 用户纠正 |
| 3 | 首次教诲在 turn 2 | **turn 3** | 硬编码 `FIRST_ATTACH_ADVICE_TIPS_TURN = 3` |
| 4 | 训练类型按 101/102/103/105/106 顺序 | **必须按枚举名对齐** | Turf↔101 Pool↔105 Dirt↔102 Slope↔103 Study↔106 |
| 5 | `target_type` 用 `ParameterType`（0-based） | **`GainParameterType`（1-based）** | 数据对不上 |
| 6 | 基础失败率在服务端 | **master 表有基础值**（520=5.20%） | `single_mode_training.failure_rate` |
| 7 | 训练增益靠服务端算 | **基础值本地有，加成在服务端** | 两条通道 |
| 8 | `TrainingCommandId.Feed=108` 是训练 | **无数据，保留值** | 查表 0 行 |
| 9 | `cr_priority` 是数值表 | **是显示排序表**（存 GainParameterType ID） | 值域分析 |
| 10 | asm 方法名可用 | **整体错位一格**，必须按 RVA | dump.cs 是 RVA 在前签名在后 |
| 11 | `RaceParameter` RVA 映射 | **0x7480dd0=GetMotivationCoef**，0x7480ed4=AdjustByMotivation | 反了 |
| 12 | 节点步长 24 字节 | **32 字节**（24+8 extra） | index 连续性校验 |
| 13 | classId 从 68 开始 | **从 69** | typeCount 占 65-68 |
| 14 | strSize 在节点后 | **在节点前**（v22 变化） | type0 解析到 1220 |
| 15 | 字符串区后无 padding | **固定 4 字节** | 1443→1447 |
| 16 | hash 恒 16 字节 | **scriptIdx>=0 时 32 字节** | type7 scriptIdx=0 越界 |
| 17 | 全程同一字节序 | **version 大端，其余小端** | targetPlatform 读到 150994944 |
| 18 | 字符串长度是大端 | **小端** | 从 1 个字符串变 113,995 |
| 19 | `advice` 与 `AdviceButton` 是一回事 | **完全无关**（后者是骏川提示） | 类型是 `SingleModeMainViewTazunaHint` |
| 20 | 技能能降低训练失败率 | **技能是赛道系统** | `charaEffectIdList` 是角色效果 |

---

## 四、还差什么

### 4.1 阻塞项

| 项 | 状态 | 工作量 |
|---|---|---|
| **APK 黑屏** | 3 个 P0 已定位，**未修** | 半小时 |
| **LZ4 边界 bug** | shader bundle 解压只出 1124/1361 | 2 小时 |
| **SF 小样本对象表** | 布局未解（非定长记录） | 数天 |

**P0 根因（已知）**：
```
1. getConstructor(Activity.class)  → 应为 ContextWrapper
2. onResume/onPause              → 应为 resume()/pause()
3. libmain.so 是 Hachimi 注入版  → 应换 libmain_orig.so (6.5 KB)
```

### 4.2 未开工

| 项 | 工作量 |
|---|---|
| Mesh 解析 | 1~2 周 |
| SkinnedMeshRenderer | 1 周 |
| AnimationClip 解析 | 1~2 周 |
| **Shader 重写/转换** | **2~8 周（最大不确定）** |
| Live 演出系统 | 数周 |
| 服务端模拟 | 2~4 个月 |
| 育成 UI | **不需要（可复用）** |

---

## 五、应该干什么（优先级）

### 第一优先：验证整条路能否走通（1 天）

```
1. 修 APK 三处 P0（半小时）
2. 装到手机，看 logcat 有没有 "Initialize engine version: 2022.3.62f2"
3. 有 → 路走通，后面所有工作都能在官方引擎上跑
   没有 → 3D 和 UI 都得完全自研，工作量翻几倍
```

**这个决策会改变后面所有工作的性质，必须先做。**

### 第二优先：Shader 路线验证（1 天）

```
1. 拿一个角色，用 Unity 内置 Toon Shader 渲染一帧
2. 和游戏截图对比
3. 差距 < 10% → 走重写路线（2~4 周）
   差距 > 30% → 需要更精细的逆向
```

### 第三优先：服务端模拟（最长工期）

客户端边界已确认，服务端逻辑全要自己写。

**有现成参考**：`umaai-project/umaai-next`（开源复刻引擎）。

---

## 六、工具应该怎么研究

### 6.1 已有工具的使用

```bash
node tools/unityfs.js <bundle>                 # 看 bundle 结构
node tools/scanall.js <dir> <out.tsv>          # 批量元信息
node tools/assetscan.js <dir> <out.txt>        # 批量资源名
node tools/paramscan.js <dir> <out.txt>        # 材质参数穷举
node tools/sf.js <CAB> [--names]               # SerializedFile
node tools/q.js "SELECT ..."                   # master.mdb
node tools/umq.js method <关键词>               # 反汇编
```

### 6.2 待建工具

| 工具 | 用途 | 依赖 |
|---|---|---|
| `renderediff.js` | 渲染差异量化（PNG 对比 + SSIM） | 无 |
| `shaderrebuild.js` | Shader 字节码反汇编 | 先修 LZ4 |
| `meshparse.js` | Mesh 顶点/骨骼解析 | 先破 SF 对象表 |
| `animparse.js` | AnimationClip 曲线解析 | 先破 SF 对象表 |

### 6.3 研究方法论（这是最重要的经验）

**① 唯一可靠的校验手段是「内部一致性」**

```
序列化文件 → 字段有 index/序号 → 必须严格连续
一旦错位立刻暴露
其他字段（version/level/size）取值范围都太宽松，看不出对错
```

**② 字节序要逐字段验证，不能假设统一**

已发现：UnityFS 头大端，SerializedFile 的 version 大端、其余小端，字符串长度小端。

**③ 边界检查必须写**

```
while (b[p] !== 0) p++;     ← p 越界后 b[p]=undefined，死循环
while (p < b.length && b[p] !== 0) p++;   ← 正确
```

**这一个 bug 让扫描从「卡死半小时」变成「25,771 个 15 分钟跑完」。**

**④ 第三方文档只作线索，结论以自有数据为准**

`umaai-project` 的文档与实测有 2 处偏差（首次教诲 turn 数、合宿窗口 turn 数）。

---

## 七、文件索引

### 本地路径

```
/sdcard/umameta/
  HANDBOOK.md              本文件
  PROGRESS.md              进度条
  reverse/REVERSE.md       逆向主文档（45+ 章）
  tools/                   8 个自研工具
  packs/full/              25,771 个 bundle
  out/
    assets_full.txt        113,995 条资源路径
    ui_full.tsv            25,771 个 bundle 元信息
    master_jp.mdb          日服 master（44.2 MB）
    ufs_test/              解包测试产物

/sdcard/Download/QQ/
  global-metadata.dat      日服 46 MB 明文 metadata
  dump.cs                  56 MB 方法签名
  jp_decompiled/           日服全套 DLL 反编译源码
```

### 仓库

```
https://github.com/xf8410/uma-offline
  reverse/REVERSE.md       逆向主文档
  tools/*.js               自研工具
  HANDBOOK.md              本文件
```

---

## 八、给接手者的话

1. **别从零开始**。REVERSE.md 有 45+ 章，先读一遍再动手。

2. **先验证 APK 能不能起来**。这是所有工作的前提，半小时就能知道结果。

3. **客户端已经挖到边界了**。再往下挖都是服务端逻辑，要么自研要么找现成实现。

4. **UI 不用愁**。`Plugins.dll` 里有完整的 A2U 运行时，直接引用。

5. **3D 最难的是 Shader**。Mesh 和 AnimationClip 都是标准格式，Shader 是编译后的字节码。

6. **方法论比结论重要**。第三节的 20 条错误记录，每一条都是踩过的坑。

