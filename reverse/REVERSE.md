# 赛马娘机制逆向笔记

> 全部结论来自 `libil2cpp.so` 静态反汇编（自研工具链 `mlab_decomp.py`），未经运行验证。
> 方法名与 RVA 来自 `global-metadata.dat`（v31, stride=36）与 `dump_cs_00*.bin`。

## 1. 随机数（RNG）

**结论：赛马娘的随机数就是 `UnityEngine.Random`（Xorshift128）。**

证据（`RandomNumber` 类，`Plugins.dll`）：

```asm
RandomNumber.SetRandomSeed(uint seed)   RVA 0x7259cf4
  mov  w0, w1
  b    #0xa902058        ; -> UnityEngine.Random.InitState

RandomNumber.GetRand(int min, int max)  RVA 0x7259d0c
  mov  w0, w1
  mov  w1, w2
  b    #0xa9021d0        ; -> UnityEngine.Random.Range

RandomNumber.GetRand(float min, float max) RVA 0x7259d1c
  b    #0xa902190        ; -> Random.Range (float)
```

### 算法（可直接复现）

```c
uint32_t x, y, z, w;

void InitState(uint32_t seed) {
    x = seed;
    y = 842502087u;   // 0x3238FD7
    z = 3579807591u;  // 0xD5648E67
    w = 273326509u;   // 0x104A9B5D
}

uint32_t Next() {
    uint32_t t = x ^ (x << 11);
    x = y; y = z; z = w;
    w = w ^ (w >> 19) ^ t ^ (t >> 8);
    return w;
}

int Range(int min, int max) {
    if (min == max) return min;
    uint32_t range = (uint32_t)(max - min);
    uint32_t limit = UINT32_MAX - (UINT32_MAX % range);
    uint32_t r;
    do { r = Next(); } while (r >= limit);
    return min + (int)(r % range);
}

float Range(float min, float max) {
    float t = (Next() & 0x7FFFFF) / 8388607.0f;
    return min + (max - min) * t;
}
```

### 推论
-
种子固定 ⇒ 整局育成/比赛完全可复现
-
可以预计算任意时间点的随机值
-
回放模式（`RaceManagerReplayBase._InitRandomNumber`）就是固定种子

## 2. 训练失败率

**结论：失败率 = 基础失败率 − (绿技能效果点数 × 2)**

证据（`SingleModeTrainingFailureRateService`）：

```asm
GetTrainingFailureRateIgnoreCharaEffect(int baseRate, IReadOnlyList<int> effectIds)
  RVA 0x9ef30c8
  ...
  0x09ef31c0  bl   #0x554213c     ; 构造效果累加器
  0x09ef31d0  bl   #0x5049140     ; SumEffectValues -> w0
  0x09ef31d4  sub  w0, w19, w0, lsl #1   ; result = base - (sum << 1)
  0x09ef31e8  ret
```

换成 C：

```c
int GetTrainingFailureRate(int baseRate, List<int> effectIds) {
    int sum = SumEffectValues(effectIds);
    return baseRate - (sum << 1);
}
```

### 实例

| 场景 | 基础率 | 效果点 | 实际失败率 |
|---|---|---|---|
| 无绿技能 | 30% | 0 | 30% |
| 1 个集中力 | 30% | 1 | 28% |
| 3 个绿技能 | 30% | 3 | 24% |
| 效果拉满 | 30% | 10 | 10% |

### 注意
-
`ISingleModeTrainingCommandEntity.get_TrainingFailureRate` 有些实现直接 `mov w0, wzr / ret`，即**恒为 0**（休息、比赛等不失败的指令）
-
基础率来自 master 表的 `SingleModeTrainingCommandEntity.failureRate` 字段

## 3. 待破解

| 机制 | 状态 |
|---|---|
| 心情系数 `get_MotivationCoef` | 待查 |
| 属性加成叠加顺序（上层/下层/合并） | 待查 |
| 五维属性计算公式 | 待查 |
| 技能发动判定 | 待查 |
| 比赛结果计算 | 待查 |

## 工具链

| 文件 | 作用 |
|---|---|
| `ci/mlab_meta.py` | 解析 `global-metadata.dat` v31（**关键：method 记录 stride=36**） |
| `ci/mlab_disasm.py` | ELF64 RVA 映射 + capstone ARM64 反汇编 |
| `ci/mlab_decomp.py` | 带符号标注的反汇编（`bl` 自动解析方法名、字段偏移标注） |
| `ci/mlab_export.py` | 导出 rva_table.txt（RVA ↔ 方法名） |
| `.github/workflows/mlab_decomp.yml` | CI 里跑反汇编，`keyword` / `limit` / `MAX_INS` 可调 |

### 关键经验

1. **metadata v31 的 method 记录是 36 字节**，不是通常的 32 —— 大部分工具按 32 解析会错位
2. **Cpp2IL 2022.0.7 的 Android 路径识别有 bug**，报 `Failed to locate any executable`，与 metadata 无关
3. 反汇编时 IL2CPP 泛型初始化（`adrp` + `bl sub_46e5a3c`）会占前 20-30 条指令，业务逻辑在后面
4. `strip` 过的 .so 没有符号，但 metadata 提供全部方法名 + RVA，两者结合即可定位任意方法
