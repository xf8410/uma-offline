# 自研技术栈全景

> 目标：不用 Unity、不用任何第三方运行时，从裸二进制一路做到能玩的游戏
> 本文只写**分层、模块、桥梁**，不写具体实现

---

## 分层总览

```
┌─────────────────────────────────────────────────────────────┐
│  L7  游戏逻辑层    育成流程 / 训练 / 比赛 / 继承               │
├─────────────────────────────────────────────────────────────┤
│  L6  场景层        UI 页面 / 3D 角色 / 相机 / 灯光             │
├─────────────────────────────────────────────────────────────┤
│  L5  运行时层      A2U 时间轴 / 骨骼动画 / 粒子 / 音频播放      │
├─────────────────────────────────────────────────────────────┤
│  L4  渲染层        GLES/Vulkan / Shader / 材质 / 网格          │
├─────────────────────────────────────────────────────────────┤
│  L3  资源层        Mesh / Texture / AnimationClip / Audio     │
├─────────────────────────────────────────────────────────────┤
│  L2  容器层        UnityFS / SerializedFile / ACB / HCA       │
├─────────────────────────────────────────────────────────────┤
│  L1  基础设施      LZ4 / 位流 / 矩阵 / 内存 / 线程 / 文件      │
├─────────────────────────────────────────────────────────────┤
│  L0  平台层        Android NDK / EGL / OpenSL / 文件系统       │
└─────────────────────────────────────────────────────────────┘
```

---

## L1 基础设施（全部自研，无依赖）

| 模块 | 职责 | 现状 |
|---|---|---|
| `Codec.Lz4Block` | LZ4 block 解压 | ✅ JS 版已通，Kotlin 版待写 |
| `Codec.Lz4Frame` | LZ4 frame 解压（master.mdb 用） | ✅ JS 版 |
| `Codec.BitReader` | 位流读取（HCA 熵解码用） | ❌ 待写 |
| `Math.Mat4/Mat3/Vec3/Quat` | 列主序矩阵库 | ✅ Kotlin 版已写 |
| `Math.Transform` | TRS 分解与合成 | ⚠️ 部分 |
| `Memory.Buffer` | 直接字节缓冲（避免 GC） | ❌ 待写 |
| `Thread.Worker` | 线程池 | ❌ 待写 |
| `IO.File` | 文件/AssetManager 访问 | ❌ 待写 |

**桥梁**：L1 不依赖任何上层，只暴露纯函数 API。

---

## L2 容器层

| 模块 | 职责 | 现状 |
|---|---|---|
| `Bundle.UnityFS` | AssetBundle 容器 | ✅ 25,771 全通 |
| `Bundle.BlockInfo` | 块表解析（含 16 字节对齐） | ✅ |
| `Serial.SerializedFile` | SF v22 头 + 类型树 + 对象表 | ✅ 25,771 全通 |
| `Serial.TypeTree` | 类型树驱动读取器 | ✅ |
| `Serial.ObjectTable` | 对象表（24 字节记录 + dataOffset 自校准） | ✅ |
| `Audio.Acb` | CriWare ACB/UTF 表 | ⚠️ 头已通，熵解码待做 |
| `Audio.Afs2` | AWB 容器（LE 字段） | ✅ 头已通 |
| `Audio.Hca` | HCA 音频解码 | ❌ 熵解码缺表 |
| `Crypto.Xor` | Uma 资源 XOR（首 256B 明文，ks[i%88]） | ✅ 已知算法 |

**桥梁**：
```
UnityFS.read(file) → { nodes[], data }
SerializedFile.parse(cabBuf) → { types[], treeEnd }
ObjectTable.parse(buf, treeEnd) → { recs[], dataOffset }
     ↓ 三者串起来
AssetGraph { objects: [{ pathID, typeID, off, byteSize, classId }] }
```

---

## L3 资源层（把 L2 的原始字节变成可用的数据结构）

| 模块 | 依赖 | 现状 |
|---|---|---|
| `Asset.Mesh` | Serial.TypeTree + 通道解码 | ✅ 15,693 面已解，GLB 已导出 |
| `Asset.Texture` | Serial.TypeTree + 格式解码 | ⚠️ 字段已通，像素待验 |
| `Asset.AnimationClip` | Serial.TypeTree + Keyframe 三尺寸 | ⚠️ 曲线数对，关键帧待修 |
| `Asset.Skeleton` | Transform + Avatar.m_TOS + BindPose | ✅ 247 节点已导出 |
| `Asset.Material` | Material + Shader 参数 | ⚠️ 参数已扫，值待解 |
| `Asset.Shader` | 编译后字节码 | ✅ Metal 明文可读 |
| `Asset.AudioClip` | ACB/AWB → HCA → PCM | ❌ 缺熵解码 |
| `Asset.Font` | Font 数据 | ❌ 待做 |
| `Asset.Prefab` | GameObject + Transform 树 | ⚠️ 部分 |

**关键桥梁 —— 类型树驱动的「万能读取器」**：
```kotlin
fun readValue(r: Reader, node: TypeNode): Any? = when (node.type) {
    "int" -> r.i32()
    "float" -> r.f32()
    "string" -> r.str()
    "TypelessData" -> r.bytes(r.i32())
    "Array" -> List(readValue(r, node.sizeNode)) { readValue(r, node.elemNode) }
    else -> node.children.associate { it.name to readValue(r, it) }
}
```
**有了这个，L3 的所有资源类型都不需要硬编码字段布局。**

---

## L4 渲染层

| 模块 | 职责 | 现状 |
|---|---|---|
| `Gfx.Context` | EGL 上下文 + 生命周期 | ✅ Kotlin 已写 |
| `Gfx.ShaderProgram` | GLSL 编译/链接/uniform | ✅ |
| `Gfx.Mesh` | VAO/VBO/EBO | ✅ |
| `Gfx.Texture` | 纹理上传（ETC2/ASTC/RGBA） | ✅ |
| `Gfx.Skinning` | 骨骼 uniform 上传 | ✅ |
| `Gfx.ToonRenderer` | 卡通渲染主逻辑 | ✅ |
| `Gfx.Shaders.*` | GLSL 源码 | ✅ |
| `Gfx.Camera` / `Light` | 相机 / 光源 | ✅ |
| `Gfx.Pipeline` | 渲染队列 / 状态机 | ❌ 待写 |
| `Gfx.Batch` | 合批 | ❌ 待做 |

**桥梁 —— 从 L3 到 L4**：
```
Mesh (Float32Array)  →  Gfx.Mesh.upload()  →  GPU VBO
Texture (Uint8Array) →  Gfx.Texture.upload() → GPU texture
Skeleton (mat4[])    →  Gfx.Skinning.update() → uniform mat4 uBones[N]
Material (参数表)     →  Gfx.ToonRenderer.setXxx() → uniform
```

**关键约束**：
- **所有 GL 资源必须在渲染线程创建**（EGL context 不能跨线程 current）
- **骨骼 uniform 上限** = `(GL_MAX_VERTEX_UNIFORM_VECTORS - 16) / 4`，实测通常 32~64
- **超过就要 UBO 或分批 draw**

---

## L5 运行时层

| 模块 | 职责 | 现状 |
|---|---|---|
| `A2U.Root` | UI 根驱动器 | ⚠️ 文档完整，代码待写 |
| `A2U.Motion` | Flash 时间轴状态机 | ⚠️ 同上 |
| `A2U.ObjectNode` | 容器节点 | ⚠️ |
| `A2U.PlaneNode` | 图片节点（九宫格） | ⚠️ |
| `A2U.TextNode` | 文字节点 | ⚠️ |
| `A2U.KeyChannel` | 关键帧通道求值 | ⚠️ |
| `A2U.StageFit` | 舞台适配（7 种模式） | ⚠️ 公式已逆向 |
| `A2U.PlaceAnchor` | 9 宫格锚点 | ⚠️ 公式已逆向 |
| `A2U.Collision` | 射线命中 + sortOrder | ⚠️ |
| `Anim.Player` | AnimationClip 播放器 | ❌ 待写 |
| `Anim.Blend` | 动画混合 | ❌ 待做 |
| `Particle.System` | 粒子系统 | ❌ 待做 |
| `Audio.Player` | 音频播放（Oboe/AAudio） | ❌ 待做 |

**桥梁 —— A2U 和渲染器之间**（这是最关键的一层）：
```kotlin
interface A2URenderer {
    fun createTexture(name: String, w: Int, h: Int, px: ByteArray): TextureHandle
    fun createMaterial(key: MatKey): MaterialHandle
    fun createMesh(kind: MeshKind, info: MeshInfo): MeshHandle

    fun nodeCreate(kind: NodeKind, name: String): NodeHandle
    fun nodeSetTransform(n: NodeHandle, pos: Vec3, rot: Quat, scale: Vec3, shear: Vec2)
    fun nodeSetMesh(n: NodeHandle, mesh: MeshHandle, mat: MaterialHandle)
    fun nodeSetColor(n: NodeHandle, mul: RGBA, add: RGBA)
    fun nodeSetUV(n: NodeHandle, offset: Vec2, scale: Vec2)
    fun nodeSetText(n: NodeHandle, text: String, font: FontHandle, size: Float, ...)
    fun nodeSetSort(n: NodeHandle, sortOrder: Int, stencilRef: Int, stencilCmp: Int, layer: String)

    fun beginFrame(camera: CameraHandle)
    fun endFrame()
}
```

**5 条铁律**：
1. **渲染器不感知 A2U 结构**，只认 `NodeHandle` + setter
2. **A2U 只写 dirty 通道**（官方就是为此设计的）
3. **坐标统一为舞台单位**，`screenScale` 在 A2U 算好
4. **sortOrder/stencilRef 由 A2U 分配**，渲染器只执行
5. **命中测试是独立接口**（不是 uGUI 的 GraphicRaycaster）

---

## L6 场景层

| 模块 | 职责 | 现状 |
|---|---|---|
| `Scene.UIManager` | UI 页面栈 / 转场 | ❌ |
| `Scene.CharaViewer` | 3D 角色展示 | ⚠️ GLB 已导出，渲染器已有 |
| `Scene.RaceView` | 赛马场 | ❌ |
| `Scene.LiveStage` | Live 舞台 | ❌ |
| `Scene.Camera` | 相机轨道/跟随 | ⚠️ 基础相机已有 |

---

## L7 游戏逻辑层

| 模块 | 职责 | 现状 |
|---|---|---|
| `Game.TrainingSystem` | 训练收益/失败率 | ✅ 1186 行 Kotlin 已写 |
| `Game.TurnSystem` | 78 回合 | ✅ |
| `Game.SupportCardSystem` | 支援卡 | ✅ |
| `Game.FestaSystem` | 祭典杯 | ✅ |
| `Game.RaceSystem` | 比赛 | ✅ |
| `Game.GameEngine` | 编排 | ✅ |
| `Game.EventSystem` | 事件 | ❌ 逆向 35% |
| `Game.Inheritance` | 继承 | ❌ 逆向 40% |
| `Game.SkillSystem` | 技能 | ❌ 未开始 |

---

## 桥梁汇总（最关键的部分）

### 桥梁 1：类型树 → 任意对象
```
SerializedFile.types[i].tree  →  Reader  →  Object
```
**一个读取器解决所有资源类型。** 这是整个架构的基础。

### 桥梁 2：AssetGraph → GPU
```
UnityFS + SerializedFile + ObjectTable
    ↓
AssetGraph { objects[] }
    ↓  按 classId 分派
Mesh / Texture / Skeleton / AnimationClip
    ↓  转成 GPU 格式
VBO / Texture / uniform
```

### 桥梁 3：A2U 数据 → 渲染指令
```
AnRootParameter
    ├─ motionParameterGroup  →  Motion 时间轴
    ├─ objectParamList       →  ObjectNode
    ├─ planeParamList        →  PlaneNode
    └─ textParamList         →  TextNode
    ↓  每帧求值
nodeSetTransform / nodeSetColor / nodeSetUV / ...
    ↓
渲染器
```

### 桥梁 4：输入 → 游戏逻辑
```
Touch/Mouse
    ↓  Ray
Collision.raycast() → HitResult[]
    ↓  按 sortOrder 取最上
Node → Component 层（Button/Scroll）
    ↓  回调
Game 逻辑
```

### 桥梁 5：游戏数据 → 显示
```
master.mdb  →  MasterRepository  →  GameEngine
    ↓
CharaState
    ↓
UI 数据绑定（每回合刷新）
```

---

## 全自研的边界

**必须自己写的（无法绕过）**：
```
L1  LZ4 / 位流 / 矩阵 / 内存
L2  UnityFS / SerializedFile / 对象表
L3  各资源的二进制解码
L4  GLES 渲染器 + GLSL
L5  A2U 运行时 / 动画播放 / 音频
L6  场景管理
L7  游戏逻辑
```

**可以考虑复用的（但用户要求全自研，所以也自己写）**：
```
物理        只需要射线检测，自己写
音频输出    Oboe/AAudio → 但也可以直接用 OpenSL ES
字体渲染    自己写 FreeType 替代品，或者用 Android 的 Paint
JSON        自己写
```

---

## 当前最大缺口（按严重程度）

| 缺口 | 影响 | 难度 |
|---|---|---|
| **HCA 熵解码** | 音频完全放不了 | 高（缺码表） |
| **AnimationClip 关键帧** | 3D 动画不动 | 中（格式已懂，读法有 bug） |
| **A2U 运行时实现** | UI 完全不显示 | 中（文档完整，代码待写） |
| **渲染器编译验证** | 3D 出不来 | 低（代码已写，需编译测试） |
| **Texture2D 像素提取** | 模型没贴图 | 低（字段已通） |

---

## 建议的实现顺序

```
第 1 步：把已有代码全部跑通（渲染器编译 + 一个角色上屏）
第 2 步：修 AnimationClip，让角色动起来
第 3 步：实现 A2U 运行时，让 UI 显示
第 4 步：HCA 解码，让游戏有声音
第 5 步：接游戏逻辑，让育成流程走通
第 6 步：比赛/继承/技能，补完机制
```

**第 1 步就能验证整条路是否可行。**
