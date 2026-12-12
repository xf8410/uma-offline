# OpenGL ES 3.1 自研渲染器 · 踩坑规范

> 来源：对自研渲染器的审查，30+ 个真实问题
> **每条都是会导致编译失败、链接失败或画面错误的具体坑**

---

## 一、骨骼 uniform 预算（最关键）

### 公式

```
4N + uModel(4) + uViewProj(4) + uNormalMatrix(3) + 光照/色带/高光/描边(8) + reserve(12)
    ≤ GL_MAX_VERTEX_UNIFORM_VECTORS
```

ES 3.0 最小值 = 256 vec4。

### 实测结论

| 骨骼数 N | 占用 vec4 | 判定 |
|---|---|---|
| **64** | **275** | **❌ 必定链接失败** |
| 56 | 243 | ⚠️ 无余量 |
| **48** | **211** | ✅ **推荐** |
| 32 | 147 | ✅ 弱机兜底 |
| 16 | 83 | ✅ 极弱机 |

### 正确做法：UBO 为主路径

```glsl
// ES 3.1 UBO，不占 vertex uniform 预算
layout(std140) uniform BoneBlock {
    mat4 uBones[128];
};
```

- ES 3.1 最小 `GL_MAX_UNIFORM_BLOCK_SIZE = 16384` 字节
- 16384 / 64 = **256 个 mat4**
- `mat4 uBones[128]` 只占 8192 字节，**完全够用**

**超过 256 骨骼**才需要 texelFetch 顶点纹理蒙皮。

### 降级阶梯（运行时 probe 实测）

```
128 → 96 → 64 → 48 → 32 → 16
```

**不要靠规范值猜**，用「真编译真链接」probe 取首个成功值。

---

## 二、GLSL 编译失败类

| # | 错误 | 正确 |
|---|---|---|
| 1 | `texture2d<half>` （Metal） | `sampler2D` |
| 2 | `half4` / `float4` | `vec4` |
| 3 | `saturate()` | `clamp(x, 0.0, 1.0)` |
| 4 | `lerp()` | `mix()` |
| 5 | `discard_fragment()` | `discard` |
| 6 | `varying` / `attribute` | `in` / `out` |
| 7 | `gl_FragColor` | 自定义 `out vec4` |
| 8 | `texture2D()` | `texture()` |
| 9 | 片元缺 `precision highp float;` | **必须加**（顶点默认 highp，片元无默认） |
| 10 | `#include` | **GLSL 没有**，CPU 端递归展开 |
| 11 | `-D` 宏注入 | **GL 无此概念**，CPU 拼串，且**必须插在 `#version` 行之后** |

### 顶点精度警告

**顶点着色器不要写 `mediump`**，否则蒙皮矩阵精度不够会抖动。

---

## 三、Kotlin/GLES API 误用

| # | 问题 | 正确 |
|---|---|---|
| 1 | 骨骼属性用 `glVertexAttribPointer` | `glVertexAttribIPointer`（type 必须 GL_INT/GL_UNSIGNED_INT） |
| 2 | `glUniformMatrix4fv` 的 offset 当字节 | **是 float 下标**，不是字节 |
| 3 | 数组 uniform 用裸名 `"uBones"` | 用 `"uBones[0]"`（部分驱动裸名返回 -1） |
| 4 | `EGL14.EGL_OPENGL_ES3_BIT` | **EGL14 里没有**，手写 `0x40` |
| 5 | 压缩纹理用 `glTexImage2D` | `glCompressedTexImage2D`，否则 `GL_INVALID_ENUM` 全黑 |
| 6 | `ByteBuffer` 忘 `nativeOrder()` | 必须 `order(ByteOrder.nativeOrder())` |
| 7 | `ByteBuffer` 忘 `position(0)` | `remaining()` 会变 0，**静默传空** |
| 8 | EBO 绑定时 VAO 已解绑 | EBO 绑定**必须在 VAO 期间** |
| 9 | 顶点 > 65535 用 `UNSIGNED_SHORT` | 用 `UNSIGNED_INT` |
| 10 | 用 `GLES31` 调 ES3.0 函数 | 用 `GLES30`（VAO/UBO/IPointer/glTexStorage2D） |

### uniform 位置断言

```kotlin
// uHightLightParam 拼写不一致会静默返回 -1
// 所有 uniform 加 requireLoc 断言
fun requireLoc(name: String): Int {
    val loc = glGetUniformLocation(id, name)
    check(loc >= 0) { "uniform $name 未找到（可能被优化掉或拼写错）" }
    return loc
}
```

---

## 四、画面错误类

### 4.1 Unity 网格是 CW 正面

```
Unity 的三角形绕序 = 顺时针（CW）
OpenGL 默认 = 逆时针（CCW）
```

**直接 `glCullFace(GL_FRONT)` 会剔掉正面！**

正确做法：
```kotlin
GLES30.glFrontFace(GLES30.GL_CW)   // 先声明 CW 是正面
GLES30.glCullFace(GLES30.GL_FRONT) // 再剔除正面 → 只画背面壳
```

### 4.2 描边宽度用世界空间会近粗远细

```glsl
// ❌ 错误：世界空间外扩
worldPos.xyz += worldNormal * uOutlineWidth;

// ✅ 正确：NDC 空间外扩，像素宽度恒定
vec4 clip = uViewProj * worldPos;
vec3 nW = normalize(uNormalMatrix * worldNormal);
vec2 dir = normalize((uViewProj * vec4(nW, 0.0)).xy);
float ndcW = 2.0 * uOutlinePixels / uScreenHeight;
clip.xy += dir * (ndcW * clip.w);
gl_Position = clip;
```

### 4.3 骨骼矩阵双重变换

```kotlin
// ❌ 错误：uBones 已含世界变换，又乘 uModel
gl_Position = uMVP * skin * vec4(aPosition, 1.0);

// ✅ 正确：CPU 端算好
// bone = inverse(meshWorld) * boneWorld * bindPoseInv
```

### 4.4 色带方向反直觉

```glsl
// ndl = dot(N,L)*0.5+0.5  →  [0,1]
// toonCoord = clamp((_ToonStep - _ToonFeather - ndl)/_ToonFeather + 1, 0, 1)
//
// ndl = step（临界）时 toonCoord = 0
// ndl = 1（正对光）时 toonCoord = 0
// ndl = 0（背光）时 toonCoord = 1
//
// 所以 ramp 纹理左边 = 亮部，右边 = 暗部
// 美术如果按「左暗右亮」画，会明暗颠倒
```

**解决**：加 `#ifdef TOON_RAMP_FLIP_X` 开关，或者采样时用 `1.0 - toonCoord`。

### 4.5 除零/未定义

```glsl
float feather = max(uToonFeather, 1e-3);          // 除零
float ty = max(uHightLightParam.y, 1e-3);         // 除零
// smoothstep(edge0 >= edge1, x) 是未定义行为
float g = 1.0 - smoothstep(0.0, 1.0, x);          // 正确写法
vec3 n = normalize(v);                            // v=0 时 NaN，先判断长度
```

### 4.6 骨骼索引越界

```glsl
// 越界读 → Adreno 可能 GPU hang
int bi = clamp(aBoneIndices[i], 0, MAX_BONES - 1);
```

### 4.7 权重不归一

```glsl
float wsum = dot(aBoneWeights, vec4(1.0));
mat4 skin = ...;
if (wsum < 1e-5) return mat4(1.0);
return skin / wsum;   // 归一化，否则整体缩放
```

---

## 五、状态管理

| 问题 | 正确 |
|---|---|
| 上一帧 `depthMask(false)` 后 clear | clear 前先 `glDepthMask(true)` |
| 忘 `glActiveTexture` | 每次 bind 前设 |
| sampler 未 `glUniform1i` | 必须显式设纹理单元 |
| `EGL_CONTEXT_LOST` 未处理 | 所有 GL 对象需整链重建 |

---

## 六、上机自检 10 条

```
1.  GL_VERSION / GL_SHADING_LANGUAGE_VERSION
2.  四个 GL_MAX_*（VERTEX_UNIFORM_VECTORS / UNIFORM_BLOCK_SIZE / TEXTURE_SIZE / VERTEX_ATTRIBS）
3.  骨骼 probe 落白名单（128/96/64/48/32/16）
4.  逐层加属性（pos → normal → uv → weights → indices）
5.  单骨骼 identity 验证（骨骼矩阵 = 单位阵时，顶点应与静态模型重合）
6.  8 级灰阶 ramp 验方向
7.  关 cull 验绕序 + 远近描边等宽
8.  索引故意设 999 验钳位
9.  切后台验上下文重建
10. logcat 零 GL_INVALID_*
```

---

## 七、UBO 的正确写法

```glsl
// toon.vert
#version 310 es
layout(std140) uniform BoneBlock {
    mat4 uBones[128];   // 8192 字节，远小于 16384 上限
};
```

```kotlin
// Kotlin
val blockIndex = GLES30.glGetUniformBlockIndex(program, "BoneBlock")
GLES30.glUniformBlockBinding(program, blockIndex, 0)
GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, ubo)

// 上传
staging.position(0)
staging.limit(count * 64)   // 64 = mat4 byte size
GLES30.glBufferSubData(GLES30.GL_UNIFORM_BUFFER, 0, count * 64, staging)
```

**关键**：`staging.position(0)` 必须调，否则 `remaining()` 可能为 0，静默传空。

---

## 八、std140 布局的坑

```glsl
// ❌ mat3 在 std140 里每列补到 vec4（48 字节）
uniform mat3 uNormalMatrix;   // 占 48 字节

// 如果 CPU 按 9 个 float（36 字节）打包 → 错位
```

**解决**：要么用 `mat4`，要么 CPU 端也补到 48 字节。
