# A2U 自研运行时设计（不依赖 Unity、不链接官方 DLL）

> 依据：`Plugins/AnimateToUnity/*.cs`（147 文件 / 60,734 行）
> 字段偏移即内存布局，是本设计的主要证据来源

## 0. 一句话模型

A2U = **Flash 时间轴**跑在 Unity 上：
一个 `AnRoot`（MonoBehaviour）持有 `AnRootParameter`（ScriptableObject），
参数里装着若干 `AnMotion`（时间轴），每个时间轴里是若干 **对象参数**（Object/Plane/Text），
每个对象参数带 8 条**关键帧通道**；每帧由 `AnRoot` 推进时间，各对象**自行插值**后写 Transform，
再交给 **MeshRenderer + TextMesh** 渲染，用 **sortOrder + stencil** 排序和遮罩，
输入用**相机射线打 collider**。

## 1. 类继承树（字段偏移实证）

```
object
├─ AnBase                       字段 0x10 → 0x138（末字段 _onAfterUpdateFirst @0x130）
│  ├─ AnObjectBase              首字段 _parentMotion @0x138  ← 正好接上
│  │  ├─ AnObject               首字段 _objParam    @0x2b8  ┐
│  │  ├─ AnPlane                首字段 _planeParam  @0x2b8  ├ 三个兄弟类
│  │  └─ AnText                 首字段 _textParam   @0x2b8  ┘
│  └─ AnMotion                  首字段 _childGameObjectTable @0x138
│
├─ MonoBehaviour
│  └─ AnMonoBehaviour           _visible@0x20 _visibleInHierarchy@0x21（size 0x28）
│     └─ AnRoot                 首字段 _parameter @0x28
│
├─ ScriptableObject
│  ├─ AnScriptableObject        （无自有字段）
│  │  ├─ AnRootParameter        首字段 _rootMotionID @0x20
│  │  ├─ AnFontParameter / AnFontIconParameter / AnFontLocalizeParameter
│  │  ├─ AnScreenSizeParameter / AnRootLocalizeParameter
│  │  ├─ AnMeshParameter / AnMeshParameterGroup
│  │  └─ AnMeshInfoParameter / AnMeshInfoParameterGroup
│  └─ AnGlobalData              首字段 _unityVersion @0x18
│
└─ 纯 [Serializable] 数据类（内嵌在 ScriptableObject 里）
   AnMotionParameter, AnMotionParameterGroup, AnLabelParameter,
   AnObjectParameterBase → AnObjectParameter / AnPlaneParameter / AnTextParameter,
   AnKeyParameter, AnValue, AnUIParameter, AnCollisionParameter,
   AnObjectControlInfo, AnObjectControlInfoParameter, AnPlayerSetting
```

**不存在 `AnSprite`**；`AnComponentBase` 存在但在 `Utility/` 下，属于「组件层」（AnButton/AnCheckButton/AnProgressBar…），和渲染对象层（AnObject/AnPlane/AnText）是两套东西。

## 2. UI 页面在 bundle 里的真实构成

**A2U 的 prefab 几乎是空的。** 视觉元素不是 prefab 里的 GameObject，而是运行时由数据创建出来的。

```
pf_fl_xxx (bundle)
├─ CAB-xxxx                        SerializedFile
│  ├─ GameObject ×1               根节点，只挂 AnRoot
│  ├─ Transform ×1
│  ├─ MonoBehaviour(AnRoot)       运行时驱动器
│  ├─ MonoBehaviour(AnRootParameter)  ★ 整个页面的数据全在这一个对象里
│  ├─ Texture2D ×N                图集
│  ├─ Material ×M                 每个图集 1 个
│  ├─ Mesh ×K                     九宫格/自定义网格（可选）
│  ├─ Font ×F                     文字字体
│  └─ AnimationClip               一般没有
```

数据图（全在一个 SerializedFile 对象里）：

```
AnRootParameter
├─ _baseScreenSize : Vector2        设计舞台尺寸（Flash 的 stage）
├─ _screenCastType : enum           7 种适配模式
├─ _fitScreen : bool
├─ _screenReferenceSize : Vector2   安全区参考
├─ _baseCameraSize : float          正交相机 half-size
├─ _baseFrameRate / _oneFrameTime   时间轴帧率
├─ _drawTextLater : bool            文字最后画的排序开关
├─ _motionParameterGroup : AnMotionParameterGroup
│   └─ _motionParameterList : AnMotionParameter[]
│        ├─ _id / _name                    "pf_fl_cmn_presentbox00"
│        ├─ _labelParamList : AnLabelParameter[]     ← Flash 的 frame label
│        │     name, timeRange, nextLabel, _objectControlInfoParamList
│        ├─ _objectParamList : AnObjectParameter[]   ← 容器节点
│        ├─ _planeParamList  : AnPlaneParameter[]    ← 图片节点
│        └─ _textParamList   : AnTextParameter[]     ← 文字节点
├─ _meshParameterGroup : AnMeshParameterGroup
│   └─ _meshParameterList : AnMeshParameter[]   贴图名 → 材质/网格
└─ _localizeParameterList : AnRootLocalizeParameter[]
```

## 3. 动画：逐帧 tween 求值，不是 AnimationClip

| 证据 | 含义 |
|---|---|
| `AnObjectParameterBase._positionKeyParamList` … `_blurKeyParamList`（8 条通道） | 每通道一个 `AnKeyParameter` |
| `AnKeyParameter._keyList` + `_keyCount` + `_GetValue(original, motion, ref startIndex, ...)` | 关键帧数组 + 带游标的求值 |
| `AnObjectBase._positionKeyIndex[] _rotateKeyIndex[] …` | 每个对象持有自己的游标，拉模式逐帧推进 |
| `_currentPosition / _prevPosition / _currentScale / _currentShear` | 双缓冲：上一帧 + 当前帧 |
| `AnRoot._baseFrameRate` / `_oneFrameTime` / `_deltaTime` | 自己的时间基 |
| `AnObjectBase._currentShear` | Flash 的 shear（斜切），Unity 没有 |

`AnMotion` 同时是**状态机**：`_currentStateType`（None/Start/Loop/End）、`_currentLabelName/_nextLabelName`、`_labelActionStart/Loop/End`、`_allObjectControlInfoList`（帧上指令：`MotionPlayByLabel` / `MotionPlayByTime`）。

## 4. 布局：自带 Flash 舞台适配系统（不走 uGUI）

**舞台适配公式**（`AnRoot._UpdateScreenSize()` 反编译可读）：

```csharp
screenBaseAspect = baseScreenSize.x / baseScreenSize.y
refW/refH = screenReferenceSize > 0 ? screenReferenceSize : baseScreenSize
S = fitScreen ? (Screen.width / Screen.height) : screenBaseAspect

if (S > screenBaseAspect) { edgeRight = baseH/2 * S;  edgeHeight = baseH/2; }   // 上下黑边
else                      { edgeRight = baseW/2;      edgeHeight = baseW/2 / S; } // 左右黑边

marginRight = edgeRight - edgeWidth  * safeMaxX
marginLeft  = edgeLeft  + edgeWidth  * safeMinX

screenScale  = (marginAspect > baseAspect) ? marginHeight/edgeHeight : marginSize/edgeWidth
```

**`_screenCastType`（AnScreenCastTypes）**：

| 值 | 名字 | 语义 |
|---|---|---|
| 0 | OthographicCamera | 正交相机缩放，可溢出 |
| 1 | ExpandBaseCanvas | 扩展画布 |
| 2 | ShrinkBaseCanvas | 收缩画布（letterbox） |
| 3 | WidthBaseCanvas | 按宽度对齐 |
| 4 | HeightBaseCanvas | 按高度对齐 |
| 5 | ConstantPixelCanvas | 像素固定 |
| 10 | Raw | 不处理 |

**单元素 9 宫格锚点**（`AnObjectBase._UpdateBasePlaceOffset`）：

```csharp
// Left 列(1,4,7) x -= screenBaseRight；Right 列(3,6,9) x -= screenBaseLeft
// Top 行(1,2,3)   y -= screenEdgeHeight；Bottom 行 y -= -screenEdgeHeight
// world = screenScale * basePlaceOffset + screenCenter
```

## 5. 交互：相机射线 → 碰撞体 → sortOrder

```
touch/mouse
  → AnTouchInput / AnMouseInput / AnRayInput
  → AnCollisionManager._GetHitObjectListWithCameraRay(pos, isScreen, mask)
       Physics.RaycastAll + _SortHitObjectList() 按 sortOrder 降序
  → AnButtonComponent / AnCheckButtonComponent 判定 Down/Up/Click/LongTouch
```

`AnCollisionTypes`：`None/Square/Circle/Square2D/Circle2D`

`AnGlobalData` 全局手感参数：`_defaultLongTouchTime`、`_scrollStartPixel`、`_scrollSpeedValue`、`_scrollAccelValue`、`_scrollIncrementValue`、`_keyInputChangeDelayTime`、`_rayInputSubmitDelay`

排序/遮罩：`AnRoot._sortOrderInterval` + `_stencilRefInterval`，运行时统一分配。`AnObjectTypes.Mask/AlphaMask/StencilMask` 用 stencil 实现 Flash 遮罩。

## 6. 必须保留的 5 个语义

1. `AnObjectBase` 的 `_prev*/_current*` 双缓冲 —— 用于插值与变化检测
2. `AnKeyParameter._GetValue(..., ref startIndex)` 的**游标** —— 顺序播放 O(1)
3. `_currentShear` —— Flash 斜切，矩阵里必须带
4. `_sortOrderIndex` / `_stencilRef` 由 `AnRoot` **统一分配**
5. `_drawTextLater` —— 文字单独一层 sort

## 7. 数据流

```
bundle 文件
  │ ① UnityFS: blocks / nodes
CAB (SerializedFile)
  │ ② 类型树 + 对象表
对象图 { GameObject, AnRoot, AnRootParameter, Texture2D, Material, Mesh, Font }
  │ ③ A2U 绑定
Runtime 树：Root → Motion → [ObjectNode | PlaneNode | TextNode]
  │ ④ 每帧：t += dt；Motion 状态机推进；各节点对 8 通道求值
Transform（localPosition / localRotation / localScale / shear→matrix）
  │ ⑤ 材质与网格
Renderer + sortOrder + stencil
  │ ⑥ 输入：相机射线 → collider → 取最上 → 组件判定
事件回调
```

## 8. 和渲染器的接口

```ts
interface A2URenderer {
  createTexture(texName, w, h, pixels): TextureHandle;
  createMaterial(matKey): MaterialHandle;
  createMesh(kind, info): MeshHandle;

  nodeCreate(kind, name): NodeHandle;
  nodeSetTransform(n, pos, rot, scale, shear?): void;
  nodeSetMesh(n, mesh, mat): void;
  nodeSetColor(n, mul, add): void;
  nodeSetUV(n, uvOffset, uvScale): void;
  nodeSetBlur(n, value, precision, quality): void;
  nodeSetText(n, text, font, size, color, outline, shadow): void;
  nodeSetSort(n, sortOrder, stencilRef, stencilCmp, layer): void;

  beginFrame(camera): void;
  endFrame(): void;
}

interface A2UHitTest {
  raycast(screenX, screenY, mask): HitResult[];
}
```

**5 条契约**：
1. 渲染器不感知 A2U 结构，只认 `NodeHandle` + setter
2. 运行时只写 dirty 通道
3. 坐标统一为舞台单位，`screenScale` 在运行时算好
4. stencil / sortOrder 由运行时决定
5. 命中测试独立接口（不是 uGUI 的 GraphicRaycaster）

## 9. 已知差异 / 风险

| 项 | 官方 | 自研建议 | 风险 |
|---|---|---|---|
| 关键帧缓动 | Flash 自定义曲线 | 线性 + 常见 ease | 中 |
| `_GetValue` 游标 | 顺序优化 | 先做二分 | 低 |
| 九宫格切分 | `AnMeshInfoParameterGroup` 复杂规则 | 4 边 + 中心简化 | 中 |
| UV 动画 | `_uvColorList` 逐顶点 | 整体 uvOffset/Scale | 中 |
| 文字排版 | 自研 `AnUtilityText`（带禁则） | 先用系统排版 | 中 |

## 10. 关键结论：packs/full 里没有 UI bundle

抽样 10 个 manifest 里 `uianimation/*` 的 hash（如 `pf_fl_cmn_badge00=QWGIRCAS5LN7KPZ4AQKNE6JXXSYMHISB`）**全部 not found**。
实际内容是 `3d/env/race/*`、`sourceresources/3d/env/cutin/*`。

**要验证 A2U 解析，必须先下载 UI bundle。** 直链：
```
https://prd-storage-game-umamusume.akamaized.net/dl/resources/iOS/assetbundles/<hash前2位>/<hash>
```
（用 GET，HEAD 会 403）
