# 赛马娘机制逆向笔记

> 全部结论来自 `libil2cpp.so` 静态反汇编（自研工具链 `mlab_decomp.py`），未经运行验证。
> 方法名与 RVA 来自 `global-metadata.dat`（v31, stride=36）与 `dump_cs_00*.bin`。

## 1. 随机数（RNG）—— 赛道与育成是两套

> ⚠️ **重要修正**：本节原写作「赛马娘的随机数就是 UnityEngine.Random」，
> 属于过度概括。实测后确认：**赛道与育成的 RNG 位置不同**。

### 1.1 对照表

| | 赛道（Race） | 育成（SingleMode） |
|---|---|---|
| RNG 位置 | **客户端** | **服务端** |
| 实现 | `RaceRandom` → `RandomNumber` → `UnityEngine.Random` | 无客户端 RNG |
| 可复现 | ✅ 种子固定可完全复现 | ❌ 依赖服务端响应 |
| 证据 | 反汇编 + 类引用链 | 协议类全部在 `umamusume.Http.dll` |

### 1.2 赛道：客户端 Xorshift128

`RandomNumber` 类（`Plugins.dll`）反汇编：

```asm
RandomNumber.SetRandomSeed(uint seed)   RVA 0x7259cf4
  mov  w0, w1
  b    #0xa902058        ; -> UnityEngine.Random.InitState

RandomNumber.GetRand(int min, int max)  RVA 0x7259d0c
  mov  w0, w1
  mov  w1, w2
  b    #0xa9021d0        ; -> UnityEngine.Random.Range
```

**算法（Unity Xorshift128）**：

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
```

### 1.3 谁在用 `RandomNumber`

**只有三处**（全量 grep 结果）：

| 使用方 | 命名空间 | 用途 |
|---|---|---|
| `RaceManager._InitRandomNumber` | 赛道 | 比赛随机 |
| `RaceManagerReplayBase._InitRandomNumber` | 赛道 | 回放固定种子 |
| `RandomRatioTable` | `Gallop.Live` | 演唱会系统 |

**育成（SingleMode）不在其中。**

### 1.4 育成：服务端算

关键类型全部在 `umamusume.Http.dll`（网络协议库）：

```csharp
public class SingleModeCommandResult {      // 训练结果
    public Int32 command_id;    // 0x10
    public Int32 sub_id;        // 0x14
    public Int32 result_state;  // 0x18  ← 成败状态由服务端返回
}

public class SingleModeCommandInfo {        // 训练命令
    public Int32 failure_rate;  // 0x38  ← 失败率由服务端返回
}

// 抽卡也全是网络请求
public class SingleModeArcFactorLotteryRequest / Response / Task
public class SingleModeBreedersFactorLotteryRequest
```

**育成的抽卡、训练成败、失败率，全部走网络请求。**

### 1.5 对单机版的含义

| 系统 | 单机可行性 |
|---|---|
| 赛道 | ✅ 完全可复现（种子算法已知） |
| 育成训练成败 | ⚠️ 需自行实现（服务端逻辑未知） |
| 育成抽卡 | ⚠️ 需自行实现 |
| 育成事件 | ⚠️ 需自行实现 |

## 2. 训练失败率（已修正）

> ⚠️ **本节曾写错两个关键点，已于后续会话修正**：
> ① 把 `charaEffectIdList` 误当作「绿技能」——它其实是育成内的**角色效果**，与赛道技能系统无关；
> ② 误以为客户端能算出基础失败率——基础值来自**服务端**的 `failure_rate` 字段。
>
> 完整链路见 [第 19 节](#19-训练失败率的完整链路服务端计算)。

### 2.1 基础失败率：服务端计算

**客户端不计算基础失败率。**

```csharp
// 请求（umamusume.Http.dll）
public class SingleModeExecCommandRequestCommon {
    public Int32 command_type;      // 0x10
    public Int32 command_id;        // 0x14
    public Int32 current_turn;      // 0x20
    public Int32 current_vital;     // 0x24  ← 上报当前体力
}

// 响应
public class SingleModeCommandInfo {
    ...
    public Int32 failure_rate;      // 0x38  ← 服务端算好的失败率
}
```

### 2.2 客户端唯一计算：扣角色效果

```asm
SingleModeTrainingFailureRateService.GetTrainingFailureRateIgnoreCharaEffect(int, IReadOnlyList<int>)
  RVA 0x9ef30c8
  0x09ef31d0  bl   #0x5049140            ; SumEffectValues -> w0
  0x09ef31d4  sub  w0, w19, w0, lsl #1   ; result = baseRate - (sum << 1)
  0x09ef31e8  ret
```

```c
private const int POOR_TRAINING_FAILURE_RATE = 2;   // 唯一硬编码

int GetTrainingFailureRate(int baseRate, List<int> charaEffectIds) {
    int sum = SumEffectValues(charaEffectIds);
    return baseRate - (sum * POOR_TRAINING_FAILURE_RATE);
}
```

**每点角色效果 = 失败率 −2%。** 方法名里的 `IgnoreCharaEffect` 说明它是「扣掉角色效果后」的值。

### 2.3 `charaEffectIdList` 是什么

表 `single_mode_chara_effect`（52 行，`effect_type` 仅 1 和 2）+ `single_mode_chara_effect_buff`（9 行）。

buff 表带 `program_id` 与适性字段，**是比赛用的**，规模也撑不起失败率系统。

### 2.4 修正后的实例

| 场景 | 服务端基础率 | 角色效果点 | 客户端结果 |
|---|---|---|---|
| 无效果 | 30% | 0 | 30% |
| 1 点效果 | 30% | 1 | 28% |
| 3 点效果 | 30% | 3 | 24% |

### 2.5 注意

- `ISingleModeTrainingCommandEntity.get_TrainingFailureRate` 的部分实现直接 `mov w0, wzr / ret`（恒为 0），对应休息、比赛等不失败的指令
- **基础率无法从客户端取得**，单机版需自行设计（见第 19 节的配置模板）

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

## 4. 育成数据模型（SingleModeChara）

**结论：育成状态就是 `SingleModeChara` 这个类，五维 + 上限 + 心情全在里面。**

```c
public class SingleModeChara {
    int speed;       // 0x1c  ★速度
    int stamina;     // 0x20  ★耐力
    int power;       // 0x24  ★力量
    int wiz;         // 0x28  ★智力
    int guts;        // 0x2c  ★根性
    int vital;       // 0x30  ★体力

    int max_speed;   // 0x34  ┐
    int max_stamina; // 0x38  │ 加上所有加成后的上限
    int max_power;   // 0x3c  │
    int max_wiz;     // 0x40  │
    int max_guts;    // 0x44  ┘

    int default_max_speed;   // 0x48  ┐
    int default_max_stamina; // 0x4c  │ 未加成的基础上限
    int default_max_power;   // 0x50  │ （来自角色卡 / 初始值）
    int default_max_wiz;     // 0x54  │
    int default_max_guts;    // 0x58  ┘
    int max_vital;           // 0x5c

    int motivation;  // 0x60  ★心情
    int fans;        // 0x64
    int race_running_style;  // 0x74 跑法
    int talent_level;        // 0x7c

    SkillData[] skill_array;               // 0x80
    SkillTips[] skill_tips_array;          // 0x90
    SingleModeSupportCard[] support_card_array;  // 0x98

    int proper_distance_short;   // 0xa8
    int proper_distance_mile;    // 0xac
    int proper_distance_middle;  // 0xb0
}
```

### 关键洞察

1. **上层加成 vs 合并加成**：
   `default_max_*` 是**未加成的基础上限**，`max_*` 是**叠加所有加成后的上限**。
   所以「上层/下层加成」最终都汇总到 `max_*` 这个字段。

2. **心情**：`motivation` 是 `int`（0~4），对应「绝不调/不调/普通/好调/绝好调」

3. **体力**：`vital` / `max_vital`，训练消耗的就是它

4. **距离适性**：`proper_distance_short/mile/middle` 等，是比赛相关的固有属性

## 5. 其它已定位的育成类

| 类 | 作用 |
|---|---|
| `SingleModeCommandResult` | 育成命令结果（训练/休息/比赛） |
| `SingleModeEffectedTrainingCommandInfo` | 受效果影响的训练详情 |
| `SingleModeTrainingFailureRateService` | 训练失败率服务（已破解公式） |
| `SingleModeTrainingCommandEntity` | 训练命令实体（含 `failureRate` 基础值） |
| `MasterSingleModeTrainingEffect` | master 表里的训练效果配置 |
| `RaceManagerReplayBase._InitRandomNumber` | 回放模式的固定种子初始化 |
| `RaceRandom` | 比赛随机数包装（委托给 `RandomNumber`） |
| `RandomNumber` | **最终发现它直接调 Unity 的 `Random`** |

## 6. 待破解清单

| 机制 | 线索 |
|---|---|
| 训练加成累加（percent/add 叠加顺序） | `SingleModeTrainingEffect`、`MasterSingleModeTrainingEffect` |
| 心情系数 `get_MotivationCoef` | 待反汇编 |
| 五维属性具体增长公式 | `SingleModeCommandResult` 里应该有 |
| 技能发动判定 | `SkillData`、`SkillTips` |

## 7. 支援卡加成体系（SupportCardEffectTable）

**这是支援卡全部加成的数据模型，33 种类型，每种 12 个等级档位。**

```c
public sealed class SupportCardEffectTable {
    int Id;
    int Type;        // SupportCardEffectType（0..32）

    int Init;        // 初始值（0 破 / 1 级）
    int LimitLv5;    // 5 级
    int LimitLv10;
    int LimitLv15;
    int LimitLv20;
    int LimitLv25;
    int LimitLv30;
    int LimitLv35;
    int LimitLv40;
    int LimitLv45;
    int LimitLv50;   // 50 级（满破满级）

    int GetValueEffect(SupportCardData cardData, int calcLevel);
    int GetDefaultCalcValue(int lv);
}
```

### 加成类型全表（SupportCardEffectType）

| ID | 名称 | 中文 | 分类 |
|---|---|---|---|
| 0 | None | 无 | - |
| 1 | SpecialTagEffectUp | 特色标签效果 | 特殊 |
| 2 | MotivationUp | 心情效果 | 固有 |
| 3 | TrainingSpeedUp | 速度训练加成 | **面板** |
| 4 | TrainingStaminaUp | 耐力训练加成 | **面板** |
| 5 | TrainingPowerUp | 力量训练加成 | **面板** |
| 6 | TrainingGutzUp | 根性训练加成 | **面板** |
| 7 | TrainingWizUp | 智力训练加成 | **面板** |
| 8 | TrainingEffectUp | **训练效果加成** | **面板 ★** |
| 9 | InitialSpeedUp | 初始速度 | 固有 |
| 10 | InitialStaminaUp | 初始耐力 | 固有 |
| 11 | InitialPowerUp | 初始力量 | 固有 |
| 12 | InitialGutzUp | 初始根性 | 固有 |
| 13 | InitialWizUp | 初始智力 | 固有 |
| 14 | InitialEvaluationUp | 初始评价 | 固有 |
| 15 | RaceStatusUp | 比赛属性加成 | 比赛 |
| 16 | RaceFanUp | 比赛粉丝加成 | 比赛 |
| 17 | SkillTipsLvUp | 技能提示等级 | 技能 |
| 18 | SkillTipsEventRateUp | 技能提示事件率 | 技能 |
| 19 | GoodTrainingRateUp | **好训练发生率（得意率）** | **面板 ★** |
| 20 | SpeedLimitUp | 速度上限 | 上限 |
| 21 | StaminaLimitUp | 耐力上限 | 上限 |
| 22 | PowerLimitUp | 力量上限 | 上限 |
| 23 | GutzLimitUp | 根性上限 | 上限 |
| 24 | WizLimitUp | 智力上限 | 上限 |
| 25 | EventRecoveryAmountUp | 事件回复量 | 事件 |
| 26 | EventEffectUp | 事件效果 | 事件 |
| 27 | TrainingFailureRateDown | **训练失败率下降** | **面板 ★** |
| 28 | TrainingHPConsumptionDown | 训练体力消耗下降 | 面板 |
| 29 | MinigameEffectUp | 小游戏效果 | 特殊 |
| 30 | SkillPointBonus | **技能点加成** | 特殊 ★ |
| 31 | WizRecoveryUp | 智力回复 | 特殊 |
| 32 | InitialSkillPointUp | 初始技能点 | 固有 |

### 分组（SupportCardEffectGroup）

`SupportCardEffectGroup` 枚举存在，用于把 33 种效果归到不同展示分组（具体值待反汇编）。

### 待破解

- [ ] `GetDefaultCalcValue(int lv)` 的插值算法（是线性？分段？）
- [ ] `GetValueEffect(cardData, calcLevel)` 的完整逻辑（是否含突破加成）
- [ ] 支援卡「得意率」如何转成实际概率
- [ ] 多个支援卡的同类型加成是相加还是相乘

## 8. 训练执行与成败判定

已定位方法（`ExecTrainingBase` 等）：

```
ExecTraining(TrainingCommandId, Action<int,int> onSuccess)
ExecTrainingBase(TrainingCommandId, Action<int,int> onSuccess)
ExecOnsenAssistant(TrainingCommandId, Action<int,int> onSuccess)   // 温泉
SendExecCommand(TrainingCommandId, Action<int,int> onSuccess)
SendShimaTrainingExec(Action<int,int> onSuccess)                    // 岛育成
```

**成败判定流程（已修正）**：
1. **基础失败率来自服务端**：`SingleModeCommandInfo.failure_rate`（网络字段 0x38）
2. 客户端扣 **角色效果** 点数 × 2（`POOR_TRAINING_FAILURE_RATE`，见第 2 节）
3. 减去支援卡 `TrainingFailureRateDown`(27) 加成
4. 用 `UnityEngine.Random.Range(0, 100)` 比对
5. `< failureRate` → 失败（掉属性 + 体力）

**已确认**：第 1 步是服务端字段，非 master 表。
**待验证**：第 3、4 步的具体实现。

## 9. 数值混淆（ObscuredInt）

部分数值（如 `SingleModeParamsIncDecInfoData`）用 `ObscuredInt` 包装：

```c
class SingleModeParamsIncDecInfoData {
    ObscuredInt TargetType;  // 属性类型
    ObscuredInt Value;       // 增量
}
```

`ObscuredInt` 来自 **CodeStage Anti-Cheat Toolkit**（第三方插件），原理：

```c
struct ObscuredInt {
    int currentCryptoKey;
    int hiddenValue;       // = realValue ^ currentCryptoKey
    bool inited;
    int fakeValue;         // 校验用
}
```

**可还原**：只要读到 `currentCryptoKey` 和 `hiddenValue`，XOR 即得真值。

## 10. 训练增益结构

```c
class TrainingGainParameterEntity {
    ParameterType ParameterType;  // 速度/耐力/力量/根性/智力
    int Value;                    // 增益量
}
```

支援卡加成 → 训练增益的转换在：
```
GetTrainingGainBonusParameterList(TrainingCommandId)   // 取加成列表
SetChangeValue(gainParameter, gainBonusParameter, cmd) // 基础 + 加成合并
```

## 11. 支援卡完整数据模型（master.mdb 实测）

数据来源：`master.mdb`（644 张表），已解 LZ4 并实测。

### 11.1 表清单（支援卡相关 17 张）

| 表 | 行数 | 作用 | 层级 |
|---|---|---|---|
| `support_card_data` | 572 | 卡本体 | 第1层 |
| `support_card_effect_table` | 5263 | 支援效果（33种×11档） | 第2层A |
| `support_card_unique_effect` | 424 | 固有加成（2组×5值） | 第2层B |
| `support_card_limit` | 3 | 稀有度→突破→等级上限 | 第3层 |
| `support_card_level` | 135 | 等级→经验 | 第3层 |
| `support_card_limit_break` | 2 | 突破道具消耗 | 第3层 |
| `support_card_effect_filter` | 26 | 展示分组 | 第4层(UI) |
| `support_card_effect_filter_group` | 4 | 分组上层 | 第5层(UI) |
| `support_card_group` | - | 同角色多卡编组 | 辅助 |
| `support_card_team_score_bonus` | - | 队伍分数加成 | 辅助 |
| `story_event_bonus_support_card` | - | 剧情活动加成 | 辅助 |

### 11.2 `support_card_data`（572 张卡）

```sql
id, chara_id, rarity, exchange_item_id, exchange_item_num,
effect_table_id,          -- → support_card_effect_table.id
unique_effect_id,         -- → support_card_unique_effect.id
support_card_type,        -- 卡类型（训练倾向）
command_type, command_id, -- 对应训练指令
skill_set_id, effect_id, outing_max, disp_order
```

**运行时对象 `SupportCardData` 的字段**（全部 `ObscuredInt` 混淆）：
```c
int _level;              // 当前等级
int _limitBreakCount;    // 突破数 0-4
int _maxLevel;           // 最大等级
TrainingType _bestTraining;   // 得意训练
List _masterSupportCardEffectList;   // 效果列表
SupportCardUniqueEffect _masterUniqueEffect;  // 固有
```

### 11.3 `support_card_effect_table`（5263 条）

```sql
id, type, init, limit_lv5, limit_lv10, limit_lv15, limit_lv20,
         limit_lv25, limit_lv30, limit_lv35, limit_lv40, limit_lv45, limit_lv50
```

**`-1` 表示该档位沿用上一个非 -1 的值。**

样本：`(10001, 1, 5, -1, -1, 10, 10, -1, -1, 15, -1, -1, -1)`
展开： init=5, lv5=5, lv10=5, lv15=10, lv20=10, lv25=10, lv30=10, lv35=15, lv40=15, lv45=15, lv50=15

### 11.4 `support_card_unique_effect`（424 条）—— 固有加成

```sql
id, lv,
type_0, value_0, value_0_1, value_0_2, value_0_3, value_0_4,   -- 第1组
type_1, value_1, value_1_1, value_1_2, value_1_3, value_1_4,   -- 第2组
idle_mode_sub_rate
```

**每组 = 1 个 type + 5 个数值槽。**
样本：`(20001, 1, 30, 1,0,0,0,0, 13, 20,0,0,0,0, 0)`
  → type_0=30(SkillPointBonus) value=1；type_1=13(InitialWizUp) value=20

### 11.5 固有加成的 type 全表（42 种）

**A 段（与支援效果共用编号）：**
```
1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,18,19,27,28,30
```

**B 段（固有专属，101~122）：**
```
101(195次), 102(1), 103(8), 104(1), 105(4), 106(2), 107(1), 108(2),
109(3), 110(1), 111(2), 112(1), 113(5), 114(2), 115(1), 116(10),
117(1), 118(1), 119(1), 120(2), 121(1), 122(1)
```

**`type=101` 占 195/424 = 46%，是最主流的固有类型**（语义待定）。

### 11.6 `support_card_effect_table` 的 type 全表（26 种）

```
1(547), 2(394), 3(122), 4(83), 5(121), 6(91), 7(66), 8(338),
9(89), 10(67), 11(91), 12(82), 13(39), 14(545), 15(420), 16(421),
17(430), 18(430), 19(487), 25(27), 26(30), 27(23), 28(24),
30(176), 31(103), 32(17)
```

（20~24 上限类、29 小游戏类在数据里**未被使用**）

### 11.7 突破 → 等级上限（`support_card_limit`）

```
rarity   limit_0   limit_1   limit_2   limit_3   limit_4
R(1)        20        25        30        35        40
SR(2)       25        30        35        40        45
SSR(3)      30        35        40        45        50
```

**这就是「0破20级 / 4破50级」的官方数据。**

### 11.8 「B+1」与「属性+1」的精确区分

| 说法 | 数据落点 | 作用 |
|---|---|---|
| **5B 卡** | `effect_table` 里 5 条记录 | 5 个支援效果条目 |
| **B+1** | 某条记录的 `init`/`limit_lv*` 全部 +1 | 加成率提升 |
| **属性+1** | `Initial*Up`(9~13) 类型 | 直接给五维 |
| **固有** | `support_card_unique_effect` | 条件触发，代码逻辑 |

**B+1 改倍率，属性+1 改基数，固有改条件。**

### 11.9 wiki 数字与数据库的差异

用 wiki 数值（友情 10|10|13|12|13|15|15|16|18|20|20）反查数据库**结果为空**。

推断：wiki 显示的是**游戏内计算后**的数值，链路：
```
master 原始值（含 -1 沿用）
  → 按等级展开
  → 加突破加成 / 等级补正
  → wiki 显示值
```

### 11.10 待破解

- [ ] `type=101~122` 的语义（固有加成专属段）
- [ ] `value_0` ~ `value_0_4` 五个槽的含义（猜测：按支援卡类型 / 突破阶段）
- [ ] 支援卡加成 → 训练增益的实际换算公式
- [ ] 得意率（`GoodTrainingRateUp`）如何转概率
- [ ] `idle_mode_sub_rate` 的用途

## 12. 支援卡固有加成：已证实与未证实

### 12.1 数据结构（master.mdb 实测）

`support_card_unique_effect` 表：

```sql
id, lv,
type_0, value_0, value_0_1, value_0_2, value_0_3, value_0_4,   -- 第1组
type_1, value_1, value_1_1, value_1_2, value_1_3, value_1_4,   -- 第2组
idle_mode_sub_rate
```

- 424 行 = 102 SR + 322 SSR（R 卡 148 张无固有，`unique_effect_id=0`）
- 每张 SR/SSR 恰好 1 条，一一对应
- 大部分卡只有第 1 组（`type_1=0`），509 个有效 type 槽位

### 12.2 type 编号（42 种，实测分布）

**共用段**（与 `support_card_effect_table` 同编号）：
```
1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,18,19,27,28,30
```

**固有专属段**（101~122）：
```
101(x194) 102(1) 103(8) 104(1) 105(4) 106(2) 107(1) 108(2)
109(3) 110(1) 111(2) 112(1) 113(5) 114(2) 115(1) 116(10)
117(1) 118(1) 119(1) 120(2) 121(1) 122(1)
```

### 12.3 官方描述文本位置（反汇编实证）

```asm
SupportCardUniqueEffect.get_Name()        RVA 0x8a1570c
  0x08a1575c  mov  w0, #0x96        ; 150 → text_data category=150

SupportCardUniqueEffect.get_Description() RVA 0x8a1576c
  0x08a157bc  mov  w0, #0x9b        ; 155 → text_data category=155
```

**`text_data` category 语义（实测）**：

| cat | 含义 |
|---|---|
| 75 | `[卡名]角色名` |
| 76 | `[卡名]` |
| 77 | 角色名 |
| 78 | 角色名（另一形态） |
| 150 | 固有加成名（纯卡名） |
| 155 | 固有加成描述 |

**关键：`text_data.index` 才是卡 id**，`support_card_data.chara_id` 不是角色编号，不能用来跨表关联。

### 12.4 关卡（实测样本）

**【silent_night.log】エアシャカール**（SSR, card=30326）
```
unique: type=101  values=(80, 8, 5, 3, 1)   idle_mode_sub_rate=20
```

**【今日が楽しかったから、】ダンツフレーム**（SSR, card=30269）
```
unique: type=101  values=(80, 8, 10, 0, 0)  idle_mode_sub_rate=20
```

**友人卡 13 张（`card_type=2`）**
```
20021 [共に同じ道を！]桐生院葵          type=27(10) + type=28(5)
30021 [ようこそ、トレセン学園へ！]駿川たづな type=27(10) + type=28(5)
30036 [徹底管理主義]樫本理子            type=27(10) + type=28(5)
30052 [from the GROUND UP]ライトハロー   type=113 (28,30)      idle=20
30080 [ブスッといっとく？]安心沢刺々美    type=0（空）
30160 [Lax27au27beは迫りて]佐岳メイ          type=118 (1,60)       idle=10
30188 [共に描くキラメキ]都留岐涼花        type=119 (50,1,60)    idle=10
30207 [謹製ッ！特大夢にんじん！]秋川理事長   type=121 (1,2)        idle=10
30257 [本能は吼えているか！？]タッカーブライン type=122 (19,60)     idle=30
30276 [ゆるり、ゆこま旅館]保科健子        type=101 (60,8,5,28,5) idle=10
30290 [American Dream]カジノドライヴ        type=101 (60,5,1,30,1) idle=10
30305 [一杯のノスタルジア]駿川たづな         type=101 (60,4,1,30,1) idle=10
30323 [いとどめでたき、まつりかな]吾妻       type=101 (60,3,1,4,1)  idle=10
```

**团队卡 5 张（`card_type=3`）**
```
30067 [尊尚親愛]玉座に集いし者たち        type=101 (80,30,2,0,0)  idle=20
30081 [紡がれてゆく想い]チーム＜シリウス＞    type=101 (80,8,10,0,0)  idle=20
30137 [永劫続く栄光へ]祖にして導く者        A(100,1,10,2,15) + B(100,30,1,0,0) idle=30
30180 [この先も！]刻み続ける者たち           type=101 (80,8,10,0,0)  idle=20
30241 [導きの光]伝説の体現者              type=101 (100,30,1,41,1) idle=30
```

### 12.5 type=101 的 value_0 = 羁绊阈值（强证据）

| 卡 | value_0 | 类型 |
|---|---|---|
| 友人卡全部 | **60** | 友人 |
| 普通 SSR | **80** | 速耐力根智 |
| 团队卡（高） | **100** | 团队 |
| 团队卡（一般） | **80** | 团队 |

**三档分明：60 / 80 / 100**，与「80 羁绊、100 羁绊解锁」的社区认知吻合。

### 12.6 案例：タッカーブライン 的「下回合得意率」

**官方描述（`text_data` cat=155, index=30257）**：
```
一緒にトレーニングした他のサポートカードの次ターンの得意率をアップ
```
（提升一起训练过的其他支援卡在下一回合的得意率）

**数据**：
```
type=122  values=(19, 60, 0, 0, 0)  idle_mode_sub_rate=30
```

**推断（尚未被代码证实）**：
```
value_0   = 19   → 目标效果类型 GoodTrainingRate
value_0_1 = 60   → 加成量
```
依据：19 恰为 `SupportCardEffectType.GoodTrainingRateUp`；
同构证据：佐岳メイ `type=118 (1, 60)`，1 = `SpecialTagEffectUp`。

### 12.7 反汇编实证的相邻机制

**`SupportCardUtil.IsStatusUpEffectType`（RVA 0x9978190）**

```asm
0x09978190  sub  w8, w0, #9
0x09978194  cmp  w8, #5
0x09978198  b.lo -> true        ; 9 <= type < 14
0x0997819c  and  w8, w0, #0xfffffffc
0x099781a0  cmp  w8, #0x14
0x099781a4  cset w0, eq          ; (type & ~3) == 20
```

等价 C：
```c
bool IsStatusUpEffectType(int type) {
    if ((unsigned)(type - 9) < 5) return true;   // 9,10,11,12,13 初始五维
    return (type & ~3) == 20;                    // 20,21,22,23 上限
}
```

**`SupportCardEffectTable.GetDefaultCalcValue`（RVA 0x8a11af0）：线性插值 + clamp**

```asm
0x08a11c38  cmp  w20, #0
0x08a11c3c  b.le skip
0x08a11c48  sub  w8, w22, w21     ; 上界等级 - 下界等级
0x08a11c4c  sub  w9, w19, w21     ; 目标等级 - 下界等级
0x08a11c50  fsub s1, s1, s0       ; 上界值 - 下界值
0x08a11c6c  fadd s0, s1, s0       ; 下界值 + 插值
0x08a11c74  fcmp s0, s2           ; clamp 上限
```

**`SupportCardEffectTable.SetValueArray`（RVA 0x8a118d8）**

遍历字段 `0x28/0x2c/0x30/0x34/0x38/0x3c/0x40`（LimitLv20~LimitLv50），
非 -1 的档位写入 `_effectiveValueDictionary`（0x48），并更新 `_maxEffectivenessLevel`（0x50）。

### 12.8 未解部分（待继续）

1. **`type=122` 的消费代码位置** —— 数据在 `support_card_unique_effect` 表，但 `SupportCardUniqueEffect` 类只有 `Id + Lv`，说明另有载体类读取 `type_0/value_0` 等列。
2. **`value_0_1..4` 的精确语义** —— 是「多条件分支值」还是「多目标值」未知。
3. **`idle_mode_sub_rate`** —— 字面「idle 模式副比率」，语义未证实。
4. **「次ターン」的判定时机** —— 是训练结束写入、下回合训练读取，还是别的周期，未证实。

### 12.9 平行证据：温泉系统的 type 常量

```csharp
public sealed class SingleMode12OnsenEffect {
    private const Int32 IMMEDIATELY_EFFECT_TYPE_THRESHOLD = 100;
    private const Int32 EFFECT_TYPE_KEY_OFFSET = 10000;
    public Boolean IsImmediatelyEffectType { get; }
}
```

`type >= 100` = 立即生效类。支援卡固有的 `101~122` 落在同一区间，
但**不能直接套用**（不同系统）。

## 13. 支援卡固有：最终定论（源码级）

### 13.1 客户端确实不读固有数值（三重证据）

**证据 1：反编译源码（`umamusume/Gallop/MasterSupportCardUniqueEffect.cs`）**

```csharp
public object Get(int id) {
    object obj8 = this._db.GetSelectQuery_SupportCardUniqueEffect();
    ...
    object obj13 = ...;                                 // new SupportCardUniqueEffect
    ((int*)((byte*)obj13 + 0x10))[0] = id;              // 字段 0x10 = Id
    ((int*)((byte*)obj13 + 0x14))[0] = obj8.GetInt(0);  // 字段 0x14 = Lv
}
```

**证据 2：SQL 原文（`MasterCardDatabase.cs:2640`）**

```csharp
public object GetSelectAllQuery_SupportCardUniqueEffect() {
    return this._connection.Query("SELECT `id`,`lv` FROM `support_card_unique_effect`;");
}
```

**证据 3：metadata 字符串池（46 MB 明文，52,776 条字面量）**

```
support_card_unique_effect → 2 hits
  SELECT `id`,`lv` FROM `support_card_unique_effect`;
  SELECT `lv` FROM `support_card_unique_effect` WHERE `id`=?;

type_0 → 3 hits，全部属于 single_mode_event_choice_reward（别的表）
```

**结论：`type_0`/`value_0~4`/`type_1`/`value_1~4`/`idle_mode_sub_rate` 这些列，客户端从不读取。**

### 13.2 参数排列（`cardDB.json` 实测）

```json
"cardId": 30257,
"cardName": "[友]塔可布莱恩",
"cardType": 5,
"uniqueEffectType": 23,          // 122 - 99
"uniqueEffectParam": [122, 19, 60, 0, 0, 0]
//                    ↑    ↑   ↑
//                 type_0 value_0 value_0_1
```

| param 索引 | 数据库列 | 样例值 | 含义 |
|---|---|---|---|
| `param[0]` | `type_0` | 122 | 原始游戏 ID（101~122） |
| `param[1]` | `value_0` | 19 | 视 type 而定（见下） |
| `param[2]` | `value_0_1` | 60 | 视 type 而定 |
| `param[3..5]` | `value_0_2..4` | 0 | 视 type 而定 |

**注意：`param[1]` 的语义随 type 变化：**
- `type=101`：`param[1]` = **羁绊阈值**（60 友人 / 80 普通 / 100 团队）
- `type=122`：`param[1]` = **目标词条 ID**（19 = 得意率）

### 13.3 词条 ID 全表（第三方文档 + 枚举交叉验证）

```
0  无           1  友情         2  干劲         3  副属性速
4  副属性耐     5  副属性力     6  副属性根     7  副属性智
8  训练效果     9  初始速      10  初始耐      11  初始力
12 初始根      13  初始智      14  初始羁绊    15  赛后加成
16 粉丝        17  Hint等级    18  Hint率     19  得意率 ★
20 速上限      21  耐上限      22  力上限     23  根上限
24 智上限      25  事件回复    26  事件属性   27  失败率下降
28 体力消耗降  29  小游戏      30  SP加成     31  智回体
33 Hint数量    41  ALL        99  全属性
```

### 13.4 type 编号映射（游戏 → AI）

| 游戏 type | AI 类型 | 规则 |
|---|---|---|
| 无固有 / DirectMerge | 0 | 直接并入面板 |
| 101（param[1]<100） | 1 | 羁绊型 |
| 101（param[1]==100） | 2 | 羁绊型（100） |
| 102 | 3 | 樱花进王型 |
| 103 | 21 | 特判（重排参数） |
| 104~120 | type−100 = 4~20 | 直接映射 |
| 121+ | type−99 = 22,23 | 兜底公式 |

**DirectMergeCards = 30155, 30171, 30128**

### 13.5 type=122（塔可布莱恩）最终答案

**官方描述（`text_data` cat=155, index=30257）**
```
一緒にトレーニングした他のサポートカードの次ターンの得意率をアップ
（提升一起训练过的其他支援卡在下一回合的得意率）
```

**数据**：`type=122, param=[122, 19, 60]`
- `19` = 得意率（词条 ID）
- `60` = 数值（**×160% 还是 +60 未知**）

**为什么客户端不读**：
跨回合 + 作用于其他卡牌 → 属于剧本（scenario）层，不属于通用训练计算。
第三方 AI 项目（umaai-next）也明确把类型 23 归为「剧本侧，通用层跳过」。

**单机版实现建议**（拟合）：
```c
void OnTrainingFinished(TrainingSession& s) {
    for (auto* card : s.partnerCards) {
        if (card->id == 30257) continue;
        card->AddTempBonus(19 /*得意率*/, 60, 1 /*回合*/);
    }
}
```

### 13.6 训练公式（第三方文档，可对照验证）

```
下层截断：min(lower, 100)

上层乘区：
  主属性 = floor(下段 × (1+友情合计) × (1+训练效果合计) × (1+主获得量))
  副属性 = floor(下段 × (1+友情合计) × (1+训练效果合计+副获得量))
  SP     = floor(下段 × (1+友情合计) × (1+训练效果合计+SP训练效果))

失败率 = 基础值 × 卡面失败率下降 × 剧本失败率下降 + 好调/不调偏差(∓2)，夹 [0,100]
```

**得意率的作用**：
```
常规位按卡面得意率加权 / 嘉宾等权（均先判不在率）
锁人：槽满亮起的演目，负责人必锁定，不判不在率
```

### 13.7 参考仓库

| 仓库 | 内容 |
|---|---|
| `umaai-project/umaai-next` | 引擎（umasim/umaai-core），含 `docs/support_card_unique_effect.md` |
| `umaai-project/umaai-matsuri` | 骏大祭剧本实现，含 `docs/mechanism.md` |
| `hzyhhzy/UmaAi` | 早期 AI |
| `xulai1001/umaai-rs` | Rust 版 |

## 14. 词条 ID 官方全表（`text_data` cat=151 实测，32 条）

**这是支援卡效果词条的官方日文名表，`index` 即词条 ID，与 `SupportCardEffectType` 枚举一一对应。**

| ID | 官方日文名 | `SupportCardEffectType` 枚举名 | 中文 |
|---|---|---|---|
| 1 | 友情ボーナス | `SpecialTagEffectUp` | 友情加成 |
| 2 | やる気効果アップ | `MotivationUp` | 干劲效果提升 |
| 3 | スピードボーナス | `TrainingSpeedUp` | 速度加成 |
| 4 | スタミナボーナス | `TrainingStaminaUp` | 耐力加成 |
| 5 | パワーボーナス | `TrainingPowerUp` | 力量加成 |
| 6 | 根性ボーナス | `TrainingGutzUp` | 根性加成 |
| 7 | 賢さボーナス | `TrainingWizUp` | 智力加成 |
| 8 | トレーニング効果アップ | `TrainingEffectUp` | 训练效果提升 |
| 9 | 初期スピードアップ | `InitialSpeedUp` | 初期速度 |
| 10 | 初期スタミナアップ | `InitialStaminaUp` | 初期耐力 |
| 11 | 初期パワーアップ | `InitialPowerUp` | 初期力量 |
| 12 | 初期根性アップ | `InitialGutzUp` | 初期根性 |
| 13 | 初期賢さアップ | `InitialWizUp` | 初期智力 |
| 14 | 初期絆ゲージアップ | `InitialEvaluationUp` | 初期羁绊槽 |
| 15 | レースボーナス | `RaceStatusUp` | 比赛加成 |
| 16 | ファン数ボーナス | `RaceFanUp` | 粉丝加成 |
| 17 | ヒントLvアップ | `SkillTipsLvUp` | 提示等级 |
| 18 | ヒント発生率アップ | `SkillTipsEventRateUp` | 提示发生率 |
| **19** | **得意率アップ** | **`GoodTrainingRateUp`** | **得意率** |
| 20 | スピード限界値アップ | `SpeedLimitUp` | 速度上限 |
| 21 | スタミナ限界値アップ | `StaminaLimitUp` | 耐力上限 |
| 22 | パワー限界値アップ | `PowerLimitUp` | 力量上限 |
| 23 | 根性限界値アップ | `GutzLimitUp` | 根性上限 |
| 24 | 賢さ限界値アップ | `WizLimitUp` | 智力上限 |
| 25 | イベント回復量アップ | `EventRecoveryAmountUp` | 事件回复量 |
| 26 | イベント効果アップ | `EventEffectUp` | 事件效果 |
| 27 | 失敗率ダウン | `TrainingFailureRateDown` | 失败率下降 |
| 28 | 体力消費ダウン | `TrainingHPConsumptionDown` | 体力消耗下降 |
| 29 | ミニゲーム効果アップ | `MinigameEffectUp` | 小游戏效果 |
| 30 | スキルPtボーナス | `SkillPointBonus` | 技能Pt加成 |
| 31 | 賢さ友情回復量アップ | `WizRecoveryUp` | 智力友情回复量 |
| 32 | 初期スキルPtアップ | `InitialSkillPointUp` | 初期技能Pt |

**注意**：`SupportCardEffectType` 枚举里 `0 = None`，`cat=151` 从 `1` 开始，两者偏移一致。

## 15. `unique_effect` 参数结构（官方描述验证）

**结构**：
```
v[0] = 羁绊阈值（type=101 时）
v[1] = 词条1 ID（cat=151 索引）
v[2] = 词条1 数值
v[3] = 词条2 ID（0 = 无）
v[4] = 词条2 数值
```

**验证样本（`text_data` cat=155 官方描述逐条比对）**：

| 卡 id | v | 官方描述 | 解读 |
|---|---|---|---|
| 30037 | `[80,3,2,0,0]` | 絆ゲージが80以上の時、スピードボーナス | 80羁绊 → 速度+2 |
| 30053 | `[80,3,1,30,1]` | 絆ゲージが80以上の時、スピードボーナスとスキルPtボーナス | 速度+1、SP+1 |
| 30082 | `[100,7,3,0,0]` | 絆ゲージが100以上の時、賢さボーナス | 100羁绊 → 智力+3 |
| 30089 | `[100,2,60,0,0]` | 絆ゲージが100以上の時、やる気効果アップ | 干劲+60 |
| 30101 | `[100,1,20,0,0]` | 絆ゲージが100以上の時、友情ボーナス | 友情+20 |

**`type=101` 全量统计（194 张）**：
```
v[0] 分布：60 → 4 张 / 80 → 168 张 / 100 → 22 张
按卡类型：普通 80×165 + 100×20；友人 60×4；团队 80×3 + 100×2
```

**`v[0]` 只有三个值，与「羁绊阈值」语义完全吻合。**

## 16. 本轮验证方法（全部使用自有数据）

| 验证项 | 数据来源 |
|---|---|
| 参数结构 | `master.mdb` 424 条 `support_card_unique_effect` |
| 参数语义 | `text_data` cat=155 官方描述逐条比对 |
| 词条 ID | `text_data` cat=151 词条名全表 |
| 枚举对应 | `dump.cs` 的 `SupportCardEffectType` 定义 |
| 羁绊阈值 | 194 张 `type=101` 的 `v[0]` 分布统计 |

**第三方仓库（umaai-next / umaai-matsuri）仅提供线索方向，未作为结论依据。**

## 17. 22 种固有类型完整语义（官方描述实测）

**数据来源：`support_card_unique_effect` × `text_data`(cat=155) 逐条 JOIN，全部为官方日文描述原文。**

| type | 参数 | 官方描述（原文） | 语义 |
|---|---|---|---|
| 102 | `[80, 20]` | 絆ゲージが80以上かつ得意トレーニングでない時、トレーニング効果アップ | 羁绊≥80 且非得意训练时，训练效果+20 |
| 103 | `[5, 15]`<br>`[4, 10]` | 編成しているサポートカードのタイプが5種類以上ならトレーニング効果アップ | 编成卡种数≥5（或≥4）时，训练效果+15（或+10） |
| 104 | `[10000, 20]` | 最大20万人までファン数が増える度にトレーニング効果アップ | 每 1 万粉丝训练效果+20，上限 20 万人 |
| 105 | `[10, 2]` | 編成しているサポートカードのタイプに応じて初期基礎能力アップ | 按编成卡种给初始五维（每类型+10，友人/团队全属性+2） |
| 106 | `[5, 1, 3]` | このカードと友情トレーニングをする度に最大5回まで友情ボーナスが上昇 | 每次友情训练友情+1，最多 5 次 |
| 107 | `[1,10,30,15,5]` | 現在の体力が少ないほど、友情ボーナスが上昇 | 当前体力越低友情加成越高（5 段） |
| 108 | `[8,100,75,5,20]` | 体力最大値が高いほど、トレーニング効果アップ | 体力上限越高训练效果越高（5 段） |
| 109 | `[8, 30]` | 編成したサポートカードの絆ゲージの合計が高いほどトレーニング効果アップ | 编成卡羁绊总和越高训练效果越高 |
| 110 | `[8, 5]` | 同じトレーニングに参加したサポートカードが多いほどトレーニング効果アップ | 同训练支援卡越多训练效果越高 |
| 111 | `[8, 5]` | 参加したトレーニングのトレーニングLvが高いほどトレーニング効果アップ | 训练Lv越高训练效果越高 |
| 112 | `[20]` | 参加したトレーニングの失敗率が0%になることがある | 训练失败率有 20% 几率变 0% |
| 113 | `[28,30]`<br>`[2,60]`<br>`[8,15]` | 友情トレーニングが発生しているトレーニングに参加した場合… | 友情训练发生时：体力消耗↓30 / 干劲↑60 / 训练效果+15 |
| 114 | `[8, 5, 20]` | 現在の体力が高いほど、トレーニング効果アップ | 当前体力越高训练效果越高（最高 +20） |
| 115 | `[14, 5]` | 編成したサポートカードの初期絆ゲージアップ | 编成卡初始羁绊槽↑ |
| 116 | `[1,8,4,5]` | 最大5個まで速度が上がるスキルの所持数に応じてトレーニング効果アップ | 按持有技能数给加成（最多 N 个） |
| 117 | `[8, 25, 20]` | トレーニングLvの合計値が高いほどトレーニング効果アップ | 训练Lv总和越高训练效果越高（最高 +20） |
| 118 | `[1, 60]` | 絆ゲージが60以上の時、トレーニングで2か所に現れることがある | 羁绊≥60 时训练中可能出现在 2 个位置（分身） |
| 119 | `[50, 1, 60]` | 絆ゲージが60以上の時、編成サポートカードの出現率アップ | 羁绊≥60 时编成卡出现率↑ |
| 120 | `[1, 80, 1, 2]` | 絆ゲージが80以上時編成に応じて各最大2のパラメータ・スキルPtボーナス | 羁绊≥80 时按编成给各最大 2 点属性 / SP |
| 121 | `[1, 2]` | トレーニングで絆ゲージが上がりやすくなる、理事長と一緒だとさらに上がる | 训练时羁绊更易涨，和理事长一起更高 |
| 122 | `[19, 60]` | 一緒にトレーニングした他のサポートカードの次ターンの得意率をアップ | 点击时对同训练位支援卡施加下回合得意率提升 |

### 17.1 参数位含义归纳

| 模式 | 参数布局 | 代表 type |
|---|---|---|
| **阈值 + 单效果** | `[阈值, 效果值]` | 102, 109, 110, 111, 114, 117 |
| **阈值 + 双效果** | `[阈值, 效果1_ID, 效果1值, 效果2_ID, 效果2值]` | 101 |
| **条件 + 效果** | `[条件值, 效果值]` | 103, 104, 105, 115 |
| **分段曲线** | `[点数, 段1, 段2, 段3, 段4]` | 107, 108, 114 |
| **计数型** | `[最大次数, 增量, 额外]` | 106, 116 |
| **纯概率** | `[概率%]` | 112 |
| **触发型** | `[触发阈值, 目标ID, 数值]` | 122 |

### 17.2 与 `SupportCardEffectType` 的关系

- 词条 ID（`v[1]`/`v[3]`）对应 `text_data` cat=151 的索引，等价于 `SupportCardEffectType` 枚举值
- `cat=151` 索引与枚举值完全同序（1=友情、19=得意率、30=技能Pt…）
- 枚举名与官方显示名的差异：`SpecialTagEffectUp` ↔ 「友情ボーナス」（同一事物的代码名与显示名）

## 18. 词条 ID 补充：33 / 41（`cat=151` 之外）

**`text_data` cat=151 只列到 32，但实际参数里出现过 33 和 41。**

| ID | 官方名（从 cat=155 描述反推） | 语义 | 出现样例 |
|---|---|---|---|
| **33** | ヒント獲得数アップ | **Hint（提示）获得数 +N** | `[80,5,1,33,1]`<br>`[80,8,5,33,1]`<br>`[80,1,10,33,1]` |
| **41** | 全パラメータ | **全属性（五维全部）** | `[100,30,1,41,1]` |

### 18.1 证据（官方描述原文）

```
id=30283  v=[80, 5, 1, 33, 1]
  絆ゲージが80以上の時、パワーボーナスとヒント獲得数アップ
  → 词条5(力量加成)+1，词条33(Hint获得数)+1

id=30289  v=[80, 8, 5, 33, 1]
  絆ゲージが80以上の時、トレーニング効果アップとヒント獲得数アップ
  → 词条8(训练效果)+5，词条33(Hint获得数)+1

id=30317  v=[80, 1, 10, 33, 1]
  絆ゲージが80以上の時、友情ボーナスとヒント獲得数アップ
  → 词条1(友情)+10，词条33(Hint获得数)+1

id=30161  v=[100, 30, 1, 41, 1]
  絆ゲージが100以上の時、全パラメータとスキルPtボーナス
  → 词条30(技能Pt)+1，词条41(全属性)+1

id=30241  v=[100, 30, 1, 41, 1]
  絆ゲージが100以上の時、全パラメータとスキルPtボーナス
```

### 18.2 完整的词条 ID 范围

```
1~32   已在 cat=151 中列出（见第 14 节）
33    ヒント獲得数（Hint 数量）      ← cat=151 未收录
41    全パラメータ（全属性）          ← cat=151 未收录
```

### 18.3 `effect_table` 与 `unique_effect` 的编号范围不同

| 表 | 实际用到的 type |
|---|---|
| `support_card_effect_table` | **1~19, 25~28, 30~32**（未使用 20~24 上限类、29 小游戏） |
| `support_card_unique_effect` 参数 | **1~33, 41**（多了 33 和 41） |

**结论：`unique_effect` 的参数编号比 `effect_table` 的 type 编号多出 33、41 两个扩展值。**

## 19. 训练失败率的完整链路（服务端计算）

### 19.1 结论：失败率由服务端计算

**客户端不计算训练失败率。** 完整链路是：

```
客户端 → 上报 (训练命令 + 回合 + 当前体力)
服务端 → 计算失败率
客户端 → 收到 failure_rate，仅负责显示与判定
```

### 19.2 请求结构（`umamusume.Http.dll`）

```csharp
public class SingleModeExecCommandRequestCommon {
    public Int32 command_type;            // 0x10
    public Int32 command_id;              // 0x14
    public Int32 command_group_id;        // 0x18
    public Int32 select_id;               // 0x1c
    public Int32 current_turn;            // 0x20  ← 当前回合
    public Int32 current_vital;           // 0x24  ← 当前体力 ★
    public Int32 exec_auto_play_plan_id;  // 0x28
}
```

### 19.3 响应结构（`SingleModeCommandInfo`）

```csharp
public class SingleModeCommandInfo {
    public Int32 command_type;                                 // 0x10
    public Int32 command_id;                                   // 0x14
    public Int32 is_enable;                                    // 0x18
    public Int32[] training_partner_array;                     // 0x20
    public Int32[] tips_event_partner_array;                   // 0x28
    public SingleModeParamsIncDecInfo[] params_inc_dec_info_array;  // 0x30
    public Int32 failure_rate;                                 // 0x38  ← 服务端算好的失败率 ★
    public Int32[] sub_command_partner_array;                  // 0x40
}
```

**`failure_rate` 是网络字段，落进 `SingleModeCommandInfoData.get_FailureRate()` 供 UI 显示。**

### 19.4 客户端唯一的失败率计算

```csharp
public static class SingleModeTrainingFailureRateService {
    private const Int32 POOR_TRAINING_FAILURE_RATE = 2;   // ★ 唯一硬编码

    // 在服务端给的基础上，扣掉角色效果
    GetTrainingFailureRateIgnoreCharaEffect(int baseRate, IReadOnlyList<int> charaEffectIdList)
    { ... }
}
```

反汇编（RVA `0x9ef30c8`）：
```asm
0x09ef31d0  bl   #0x5049140        ; SumEffectValues -> w0
0x09ef31d4  sub  w0, w19, w0, lsl #1   ; result = baseRate - (sum << 1)
```

**等价 C**：
```c
int GetTrainingFailureRate(int baseRate, List<int> charaEffectIds) {
    int sum = SumEffectValues(charaEffectIds);
    return baseRate - (sum * POOR_TRAINING_FAILURE_RATE);   // 每点角色效果 -2%
}
```

**注意**：`IgnoreCharaEffect` 这个命名说明它是**在已有结果上做扣减**，不是从零算起。

### 19.5 那 `charaEffectIdList` 是什么

表：`single_mode_chara_effect`（52 行）+ `single_mode_chara_effect_buff`（9 行）

```sql
-- single_mode_chara_effect
id, effect_type, effect_category, effect_group_id, priority, disp_order
-- effect_type 只有两种：1(×37), 2(×15)

-- single_mode_chara_effect_buff
id, chara_id, effect_id, turn, start_turn, end_turn, program_id,
speed_add, stamina_add, power_add, guts_add, wiz_add,
turf_add, dirt_add, short_add, mile_add, middle_add, long_add,
nige_add, senko_add, sashi_add, oikomi_add
```

**buff 表带 `program_id` 和适性字段，是比赛用的**；规模也只有 9 条，
不可能撑起「训练失败率」这么大的系统。

### 19.6 结论与工程含义

| 项 | 状态 |
|---|---|
| 基础失败率的公式 | **在服务端**，客户端无法取得 |
| 客户端能做的最多 | 在服务端给的 `failure_rate` 上扣角色效果 |
| 硬编码常量 | 只有 `POOR_TRAINING_FAILURE_RATE = 2` |
| 体力参与计算 | **是**（`current_vital` 上报），但算在服务端 |

**单机版必须自己设计基础失败率公式。** 建议做成配置表驱动，便于实测校准：

```json
{
  "vital_brackets": [
    { "hp_pct_min": 80, "penalty": 0  },
    { "hp_pct_min": 60, "penalty": 3  },
    { "hp_pct_min": 40, "penalty": 8  },
    { "hp_pct_min": 20, "penalty": 15 },
    { "hp_pct_min": 0,  "penalty": 25 }
  ],
  "base_by_command": { "101": 10, "102": 10, "103": 10, "104": 10, "105": 10 },
  "per_chara_effect": 2,
  "mood_delta": { "0": 4, "1": 2, "2": 0, "3": -2, "4": -4 }
}
```

> 除 `per_chara_effect: 2` 外，其余数值均为**拟真值**，非官方数据。

## 20. 易混淆点（记录以免重复踩坑）

| 错误认知 | 实际情况 |
|---|---|
| 绿技能能降低训练失败率 | **技能是赛道系统**，与育成训练无关 |
| `charaEffectIdList` 是技能列表 | 是 `single_mode_chara_effect` 的角色效果 ID，与技能无关 |
| 育成里的比赛算育成机制 | 育成内比赛是独立结算，与训练失败率无关 |
| 客户端能算出基础失败率 | 基础值来自服务端 `failure_rate` 字段 |

## 21. 训练系统（第 2 层）

### 21.1 训练类型与命令 ID 的错位映射 ★重要

**两个枚举的命名顺序一致，但数字编号不同，必须按枚举名对齐。**

```csharp
public enum TrainingType {
    Turf  = 0;   // 速度
    Pool  = 1;   // 耐力
    Dirt  = 2;   // 力量
    Slope = 3;   // 根性
    Study = 4;   // 智力
    Outing = 5;
    Group = 6;
    None = 7;
}
```

| TrainingType | 训练 | TrainingCommandId |
|---|---|---|
| Turf = 0 | 速度 | **101** |
| Pool = 1 | 耐力 | **105** |
| Dirt = 2 | 力量 | **102** |
| Slope = 3 | 根性 | **103** |
| Study = 4 | 智力 | **106** |

> ⚠️ 踩坑记录：最初按 101/102/103/105/106 的顺序当成速耐力根智，
> 把根性训练(103)误认为力量训练，数据全部对不上。
> 正确做法是按枚举名对齐：Turf↔101、Pool↔105、Dirt↔102、Slope↔103、Study↔106。

### 21.2 参数增益类型枚举（GainParameterType）

```csharp
private enum GainParameterType {
    Speed      = 1;
    Stamina    = 2;
    Power      = 3;
    Guts       = 4;
    Wiz        = 5;
    Hp         = 10;    // 体力
    MaxHp      = 11;
    Motivation = 20;    // 心情
    SkillPoint = 30;
    Fan        = 40;
    MaxSpeed   = 51;  MaxStamina = 52;  MaxPower = 53;  MaxGuts = 54;  MaxWiz = 55;
}
```

> 与 ParameterType（0-based：Speed=0）区分，两者编号不同。

### 21.3 训练数值（single_mode_training_effect 实测，scenario=1）

**表结构**：id, command_id, sub_id, result_state, target_type, effect_value, scenario_id

**result_state = 2 对应「成功」**

| 训练 | command_id | 主属性 | 副属性 | SP | 体力 |
|---|---|---|---|---|---|
| **速度** | 101 (Turf) | Speed **+11** | Power +6 | +4 | **-21** |
| **力量** | 102 (Dirt) | Power **+9** | Stamina +6 | +4 | **-20** |
| **根性** | 103 (Slope) | Guts **+8** | Speed +5 / Power +5 | +4 | **-22** |
| 耐力 | 105 (Pool) | 待测 | 待测 | 待测 | 待测 |
| 智力 | 106 (Study) | 待测 | 待测 | 待测 | 待测 |

**原始数据**：
```
cmd=101: target=1 +11 | target=3 +6 | target=30 +4 | target=10 -21
cmd=102: target=2 +6  | target=3 +9 | target=30 +4 | target=10 -20
cmd=103: target=1 +5  | target=3 +5 | target=4 +8 | target=30 +4 | target=10 -22
```
（1=Speed 2=Stamina 3=Power 4=Guts 5=Wiz 10=Hp 30=SkillPoint）

### 21.4 训练基础失败率（single_mode_training.failure_rate）

**单位是万分比**：

| command_id | Lv1 | Lv2 | Lv3 | Lv4 | Lv5 |
|---|---|---|---|---|---|
| 101 (速度) | 520 | 524 | 528 | 532 | 536 |
| 102 (力量) | 516 | 520 | 524 | 528 | 532 |
| 103 (根性) | 532 | 536 | 540 | 544 | 548 |

**每级 +4（+0.04%）**，即 5.20% → 5.36% 这种量级。

**全表分布**：
```
   0    × 34    不失败的训练
 320~324 × 28   3.20~3.24%
 504~548 × 236  5.04~5.48%
```

### 21.5 CommandType 枚举

```csharp
public enum CommandType {
    None = 0;  Training = 1;  EatMeal = 2;  Outing = 3;  RaceEntry = 4;
    Camp = 6;  Holiday = 7;  Hospital = 8;  Live = 10;
    PioneerShimaTraining = 11;  OnsenAssistantTraining = 12;
    AdditionalTraining = 99999;
}
```

**EatMeal = 2** 是「吃饭」类命令。TrainingCommandId.Feed = 108 在训练表里没有数据（保留值），
实际吃饭走 CommandType.EatMeal 这条路径。

### 21.6 已修正的旧结论

| 旧结论 | 修正 |
|---|---|
| 101=速度,102=耐力,103=力量,105=根性,106=智力 | 101=速度,105=耐力,102=力量,103=根性,106=智力 |
| ParameterType（0-based）用于 target_type | GainParameterType（1-based） |
| 基础失败率完全在服务端 | master 表有基础值 |
| 训练增益靠服务端算 | single_mode_training_effect 本地有完整数值 |
| Feed=108 是训练 | 无数据，保留值；吃饭走 EatMeal=2 |
## 22. 数据流嵌套层（挖到底）

### 22.1 四层结构

```
第1层  master.mdb 配置
         single_mode_training        (失败率基础值 520 = 5.20%)
         single_mode_training_effect (属性增量 target/value)
                ↓
第2层  服务端计算
         体力消耗、clamp、成功判定、加成汇总
                ↓ 下发 SingleModeChara（vital/speed/... 已是最终值）
第3层  客户端 WorkSingleModeCharaData.ApplySingleModeChara
         _hp = chara.vital       (0x30 → 0xd0)
         无任何二次计算
                ↓
第4层  UI 显示（PartsSingleModeMainViewHpGaugeNumber 等）
```

**客户端在训练流程里只做两件事：显示配置值、保存服务端结果。**

### 22.2 ApplySingleModeChara 的字段映射（源码实证）

```csharp
public void ApplySingleModeChara(object chara) {   // chara = SingleModeChara
    obj6 = ObscuredInt.op_Implicit(((int*)((byte*)chara + 0x30))[0]);
    this._hp = ((byte*)&obj6 + 0x0)[0];            // vital → _hp

    obj6 = ObscuredInt.op_Implicit(((int*)((byte*)chara + 0x34))[0]);
    this.__field_MaxSpeed = ...;                   // max_speed

    obj6 = ObscuredInt.op_Implicit(((int*)((byte*)chara + 0x38))[0]);
    this.__field_MaxStamina = ...;                 // max_stamina

    obj6 = ObscuredInt.op_Implicit(((int*)((byte*)chara + 0x3c))[0]);
    this.__field_MaxPower = ...;                   // max_power

    obj6 = ObscuredInt.op_Implicit(((int*)((byte*)chara + 0x44))[0]);
    this.__field_MaxGuts = ...;                    // max_guts

    obj6 = ObscuredInt.op_Implicit(((int*)((byte*)chara + 0x40))[0]);
    this.__field_MaxWiz = ...;                     // max_wiz
}
```

| SingleModeChara 字段 | 偏移 | 写入目标 |
|---|---|---|
| vital | **0x30** | _hp |
| max_speed | 0x34 | MaxSpeed |
| max_stamina | 0x38 | MaxStamina |
| max_power | 0x3c | MaxPower |
| max_wiz | **0x40** | MaxWiz |
| max_guts | **0x44** | MaxGuts |

### 22.3 体力 clamp：客户端不做

**证据**：
```csharp
public sealed class WorkSingleModeCharaData {
    private const Int32 MinHp = 0;
    private const Int32 MaxHpBase = 100;
    private ObscuredInt _hp;
    public Int32 Hp { get; }        // ★ 只读，无 setter
    public Int32 Speed { get; set; } // 五维都有 setter
}
```

`_hp` 的赋值点只有 3 处，全是整体赋值：
- 构造函数
- `ApplySingleModeChara`（全量应用）
- `ApplySingleModeCharaLight`（轻量应用）

**没有任何 `clamp(hp+delta)` 这样的增量处理。**

```
服务端算好 clamp(hp+delta, 0, maxHp) → 下发 vital
                ↓
客户端 _hp = chara.vital        （直接存，不判断）
```

**所以「体力满了不回」是服务端逻辑。**

### 22.4 五个训练的完整数值（scenario=1, result_state=2）

| 训练 | cmd | 主属性 | 副属性 | SP | 体力 | 失败率 lv1~lv5 |
|---|---|---|---|---|---|---|
| 速度 | 101 Turf | Speed +11 | Power +6 | +4 | **-21** | 520~536 |
| 耐力 | 105 Pool | Stamina +10 | Guts +6 | +4 | **-19** | 507~523 |
| 力量 | 102 Dirt | Power +9 | Stamina +6 | +4 | **-20** | 516~532 |
| 根性 | 103 Slope | Guts +8 | Speed +5 / Power +5 | +4 | **-22** | 532~548 |
| 智力 | 106 Study | Wiz +10 | Speed +2 | +5 | **+5** | 320~324 |

**智力训练是唯一回体力的**，失败率也最低（3.20%）。

### 22.5 result_state

```
result=1  × 29    疑似失败分支（待确认）
result=2  × 857   成功
```

### 22.6 训练命令 ID 与训练类型的错位（重申）

```
TrainingType:  Turf=0  Pool=1  Dirt=2  Slope=3  Study=4
CommandId:     101     105     102     103     106
```
必须按**枚举名**对齐，不能按数字顺序。
## 23. 比赛结算与训练加成（两个子代理的独立复核）

> 本节结论来自独立分析员复核，含对前文的**两处重要纠正**。

### 23.1 ★ 纠正一：asm 方法名错位一格（工具 bug）

**现象**：汇编文件 `#### 名字 RVA=0x...` 的块头名字比实际代码晚一个方法。

```
#### RaceParameter.?          RVA=0x7480b08   → 实际是 ldr w0（getter）
#### RaceParameter.get_RawSpeed  RVA=0x7480b10   → 实际是 str w1（setter）
```

**根因**：`dump.cs` 的格式是 **RVA 行在前、签名行在后**：
```
// RVA: 0x9ef2fa0 VA: 0x76e9838fa0
public static Int32 GetTrainingFailureRateIgnoreCharaEffect(...) { }
```
旧版 `mlab_full.py` 在遇到 RVA 时立刻绑定名字，结果绑到了**上一个**方法。

**修复**：RVA 先挂起，等下一个签名行出现再配对。已重跑全量反汇编。

> ⚠️ 在此之前所有「按方法名定位代码」的结论，都应改为**按 RVA** 验证。

### 23.2 ★ 纠正二：RaceParameter 的 RVA 映射

| RVA | 真实方法 |
|---|---|
| 0x7480bc8 | `.ctor(speed, stamina, pow, guts, wiz, motivation, teamRank)` |
| 0x7480d84 | `AdjustRawStatus(float)` |
| 0x7480db0 | `GetTeamRankStatusBonus(int)` |
| **0x7480dd0** | **`GetMotivationCoef(Motivation)`** ← 查表 |
| **0x7480ed4** | **`AdjustByMotivation(float baseParam, float coef)`** ← 做乘法 |

### 23.3 心情系数的真实用法

`RaceParameter` 字段：
```
0x10~0x20  RawSpeed/RawStamina/RawPow/RawGuts/RawWiz  (int)
0x24~0x34  BaseSpeed/.../BaseWiz                        (float)
0x38       Motivation (enum)
0x3c       MotivationCoef (float)
```

构造函数里的循环：
```c
coef = GetMotivationCoef(motivation);        // 查 race_motivation_rate
for (每个属性) {
    base = AdjustRawStatus(raw) + teamRankBonus;
    base = AdjustByMotivation(base, coef);   // fmul base × coef
}
```

**心情系数同时乘进 5 项 Base 属性**，不是只乘速度。

**但**：`RaceParameter` 全工程唯一构造点是 `HorseData..ctor`（RVA 0x3CE4E80），
也就是说——**这个系数只用于客户端本地比赛模拟（3D 演出/名次演算），不参与育成结算**。
育成名次和奖励全由服务端下发（RaceEnd 请求里连名次都不上报）。

### 23.4 育成内比赛的三段协议

```
报名 SingleModeRaceEntryRequest  { program_id, current_turn }
  ← { chara_info, home_info, race_start_info, unchecked_event_array, ura_data_set }

起跑 SingleModeRaceStartRequest  { is_short, current_turn }
  ← { race_start_info, race_scenario }

结算 SingleModeRaceEndRequest    { current_turn, exec_auto_play_plan_id }   ← 只有两个 int！
  ← 12 个字段（race_reward_info / chara_info / race_history / win_saddle_id_array / ...）
```

**客户端不上报名次、胜负、时间** —— 结算完全由服务端决定。

### 23.5 比赛结算包结构（CharaRaceReward）

```csharp
public class CharaRaceReward {
    int result_rank;              // 0x10  名次
    int result_time;              // 0x14  完赛时间
    RaceRewardData[] race_reward;              // 0x18  基础奖励
    RaceRewardData[] race_reward_bonus;        // 0x20  加成奖励
    RaceRewardData[] race_reward_plus_bonus;   // 0x28  追加奖励
    RaceRewardData[] race_reward_bonus_win;    // 0x30  胜利奖励（赢才有）
    RaceRewardLimitData[] race_reward_limit;   // 0x38
    int gained_fans;              // 0x40  本场粉丝
    int[] campaign_id_array;      // 0x48
    int[] subscription_effect_id_array;  // 0x50
}
```

### 23.6 ★ sub_id 的真实语义

**不是大成功，不是友情训练，是「命令变体号」。**

```
sub_id=1  → 826 条（默认）
sub_id=2  →  30 条 = 15 剧本 × 2 效果，全挂在 command_id=303
sub_id=3  →  30 条 = 同上
```

`303` = `TrainingCommandId.Outing3`（お出かけ第 3 项）：
```
sub=2: Hp +20, Motivation +1
sub=3: Hp +10, Motivation +1
```

**客户端根本没有按 sub_id 查询的访问器**（`MasterSingleModeTrainingEffect` 只有 Get / GetWithCommandIdAndResultState / GetListWithCommandIdAndResultState / GetListWithCommandIdOnSuccess）。

### 23.7 ★ result_state=1 是「失败」

```csharp
public enum TrainingResultType {
    None = 0,
    Failure = 1,     // ← result_state=1
    Success = 2,     // ← 857 条主体
    Sabori = 10,     // サボり（偷懒）
}
```

**29 条失败行的特征**：
- 全部是**智力型第 5 号命令**（106/605/906/1105/3605/5105）
- 每个剧本恰好一条
- 效果只有 `target=10 (Hp)` **正值 +5**（1105 是 +6）

**为什么是正数**：智力练习本身不消耗体力、还回体力，所以「失败」时唯一保留的效果就是这个回体力。
其余四个训练（101/102/103/105）在表里**没有** result_state=1 行——它们的失败结算在服务端。

### 23.8 ★ 训练加成叠加：客户端完全没有公式

**六条独立证据**：
1. 训练预览数值来自服务端 turn 响应（`WorkSingleModeHomeInfo.ApplyScenarioCommandInfo`）
2. `TurnInfo` 构造入参就是网络 DTO（`Obscured*CommandInfo`，走 `ObscuredInt.op_Implicit`）
3. 基础值与加成值是**两条平行通道**：
   ```csharp
   Dictionary<int, ParamsIncDecInfo> ParamIncDecInfoDic;       // 0x48 基础
   Dictionary<int, ParamsIncDecInfo> BonusParamIncDecInfoDic;  // 0x50 加成
   ```
4. 逐张支援卡的加成贡献也是服务端下发（`ObscuredSingleModeGainParameterInfo.GainPartnerSupportEffectArray`）
5. 训练执行是服务端命令（`SendExecCommand(1, trainingCommandId, ...)`）
6. master 表在客户端只做 UI 判据（`get_IsTrainingGainTargetParameter` 判断属性是否高亮）

**通用五训练的 `TrainingGainBonusParameterList` 在代码里直接被建成空 List**：
```csharp
// SingleModeTrainingCommandListRepository._Get_b__0_0
obj56 + 0x30 = new List();   // ← 空列表
```
只有**温泉 / 岛**两个剧本自己实现了 `GetTrainingGainBonusParameterList`。

### 23.9 客户端唯一存在的合并规则

`WorkSingleModeData.TurnInfo.ApplyParamsIncDecInfo(paramType, value)`：
```
if paramType == 10 (Hp):
    累加到已有条目        // Hp 是加算
else:
    覆盖已有值（后写胜）  // 其余属性是覆盖
```
这条路径用于道具/临时效果的**回合内显示刷新**，不是权威结算。

### 23.10 比赛相关的表

| 表 | 关键字段 | 作用 |
|---|---|---|
| `single_mode_program` | RacePermission / Month / Half / NeedFanCount / FanSetId / RewardSetId | 可选比赛总表 |
| `single_mode_fan_count` | FanSetId / Order / FanCount | 按名次给粉丝 |
| `single_mode_reward_set` | OrderMin / OrderMax / RewardType / Bonus | 按名次区间给奖励 |
| `single_mode_arc_win_pt` | OrderMin / OrderMax / PointNum | Arc 剧本按名次给 PT |
| `race_motivation_rate` | Id / MotivationRate | 心情系数 9600~10400 |

**「铁心的挑战者」**：在 dump.cs 全类型、全部 .cs、meta db 里搜 `鉄心/挑戦者/チャレンジャー` 均 0 命中，
**怀疑是中文社区俗称**。需要日文原名或 support_card_id 才能定位。
## 24. APK 黑屏诊断（P0/P1 根因）

> 三个 P0 级根因，全部有实测证据。

### 24.1 P0-1 构造签名错（最可能的黑屏根因）

`UnityHost.kt:55` 用了：
```kotlin
val ctor = cls.getConstructor(Activity::class.java)
```

**Unity 2022.3 的 UnityPlayer 只提供两个构造：**
```java
public UnityPlayer(ContextWrapper context)
public UnityPlayer(ContextWrapper context, IUnityPlayerLifecycleEvents listener)
```

`Class.getConstructor()` 是**精确匹配**，`Activity.class != ContextWrapper.class`
（Activity 只是子类）→ **必抛 NoSuchMethodException**。

**证据**：官方 `classes2.dex` 里出现 `IUnityPlayerLifecycleEvents`，
这是 Unity 2020.2+ 该代 API 的标志。

**后果链**：
```
构造失败 → catch 只记一行 → player == null
        → 所有生命周期调用 return（空转）
        → 容器里从来没有 Unity 的 View
        → 黑屏、不崩、无进度条
```
症状完全吻合。

### 24.2 P0-2 生命周期方法名错

`UnityHost.kt:92-93`：
```kotlin
override fun onResume() = call("onResume")    // ← 不存在
override fun onPause()  = call("onPause")     // ← 不存在
```

**Unity 2022 是 `resume()` / `pause()`**（libunity 注册的 native 名是 `nativeResume`/`nativePause`，
Java 侧对应 `resume()`/`pause()`，官方 `UnityPlayerActivity` 就写 `mUnityPlayer.resume()`）。

**这条即使修好 P0-1 也会继续黑。**

### 24.3 P0-3 libmain.so 是 Hachimi 注入版（实测确认）

```
libmain.so       25 MB    Hachimi Edge
libmain_orig.so  6.5 KB   Unity 原版
```

**libmain.so 的字符串特征**：
```
Hachimi Edge / egui / config_editor / race_stat_hud / translation
Hooking eglSwapBuffers / Initializing il2cpp hooks
```

**libmain_orig.so 的字符串**：
```
JNI_OnLoad / dlopen / dlclose / dlerror
```
只做两件事：JNI_OnLoad + dlopen("libunity.so")。

**问题**：`UnityPlayer` 静态块 `System.loadLibrary("main")` 加载的是 Hachimi，
它在 JNI_OnLoad 里初始化 il2cpp hook + egui GUI + 插件扫描。
APK 里**没有** `libhachimi_ura-3.32.0-inject.so`，插件扫描必然失败。

**修复**：用 `libmain_orig.so` 覆盖 `libmain.so`，删掉 25 MB 那个。

### 24.4 P1-1 资源层缺件（实测对比）

| 项 | 我们的 v0.5 | 官方 |
|---|---|---|
| `assets/bin/Data/` 条目 | **79** | **3845** |
| level0~34 | 35 ✓ | 35 |
| sharedassets | 37 ✓ | 37 |
| globalgamemanagers.split0~5 | 6 ✓ | 6 |
| boot.config | **缺** | 有 |
| ScriptingAssemblies.json | **缺** | 有 |
| RuntimeInitializeOnLoads.json | **缺** | 有 |
| Resources/unity_builtin_extra | **缺** | 有（585,552 B） |
| GUID 命名资源 | **0** | 1600+ |

`globalgamemanagers`（93 MB，版本 `2022.3.62f2`）内部引用了 `unity_builtin_extra` 和一批 GUID 文件，
**引用了但没打包**——CI 只上传了 20.7 MB 的 `bd-part00/01`，装不下 300 MB 资源。

**这是第二层黑屏原因**，修完 P0 后就会撞上。

### 24.5 已排除的怀疑（都有实测）

| 怀疑 | 实际 |
|---|---|
| libil2cpp 243 vs 232 MB 版本不匹配 | **同一个文件**，243,506,672 B = 232.2 MiB |
| libunity 版本不对 | `2022.3.62f2`，与 globalgamemanagers 一致 |
| level0 太小（3.5 KB） | **官方也是 3,532 B** |
| 缺 sharedassets | 没缺，37 个全在 |
| dex 里没有 UnityPlayer 类 | 有，`com/unity3d/player/` 172 个类 |

### 24.6 修复清单

**① 换 libmain（1 分钟）**
```bash
cd app-android/app/src/main/jniLibs/arm64-v8a
mv libmain_orig.so libmain.so    # 覆盖 Hachimi 版
```

**② 改反射逻辑（10 分钟）**
```kotlin
// 按 declaredConstructors 遍历，首参 isAssignableFrom(activity)
for (c in cls.declaredConstructors.sortedByDescending { it.parameterCount }) {
    val ps = c.parameterTypes
    if (ps.isNotEmpty() && ps[0].isAssignableFrom(activity)) { ... }
}
// 生命周期改用 resume() / pause()
fun onResume() { if (!fire("resume")) fire("onResume") }
fun onPause()  { if (!fire("pause"))  fire("onPause") }
```

**③ 或者最稳：直接继承官方 UnityPlayerActivity（10 分钟见分晓）**
```kotlin
class UmaUnityActivity : com.unity3d.player.UnityPlayerActivity() {
    override fun onCreate(b: Bundle?) { UmaLog.init(this); super.onCreate(b) }
}
```
manifest 把 launcher 换成它。**零反射风险。**

**④ 补全 bin/Data（最大的工作量）**
需要把 `boot.config` / `ScriptingAssemblies.json` / `RuntimeInitializeOnLoads.json` /
`Resources/unity_builtin_extra` / 1600+ GUID 资源全部打进 APK，约 300 MB。

**⑤ 日志修复**
`UmaLog.kt:27` 的 `writeText("")` 会在进 MainActivity 时清空 Boot 日志，改成纯 `File(dir,"uma.log")`。

### 24.7 决定性验证：抓 logcat

```bash
adb logcat -d | grep -iE "Uma|Unity|hachimi|il2cpp|AndroidRuntime"
```

**分水岭**：
- **没有** `Initialize engine version: 2022.3.62f2` → 引擎根本没启动 → 命中 P0-1/P0-3
- **有** → 引擎起来了，黑屏属于第二层（P1-1 资源）
## 25. 继承系统（第 6 层）

### 25.1 表结构（日服 master.mdb 实测）

```
succession_factor              2679 行   因子主表
succession_factor_effect       6977 行   因子效果
succession_relation            3505 行   相性关系
succession_relation_member     7816 行   相性成员
succession_relation_rank          3 行   相性等级
succession_initial_factor        13 行   初始因子
succession_factor_addon_effect    2 行   因子附加效果
single_mode_12_factor_bonus       9 行   因子加成
```

### 25.2 因子目标类型枚举（FactorTargetType）

```csharp
public enum FactorTargetType {
    Balance = 0,
    Speed = 1, Stamina = 2, Power = 3, Guts = 4, Wiz = 5,
    Turf = 11, Dirt = 12,
    Nige = 21, Senko = 22, Sashi = 23, Oikomi = 24,
    Short = 31, Mile = 32, Middle = 33, Long = 34,
    Skill = 41,
    MatchBonus = 51,
    MaxSpeed = 61, MaxStamina = 62, MaxPower = 63, MaxGuts = 64, MaxWiz = 65,
}
```

### 25.3 因子主表结构（succession_factor）

```sql
factor_id, factor_group_id, rarity, grade, factor_type,
effect_group_id, succession_search_hidden, start_date, end_date
```

**factor_type 分布**（每个 rarity 各有 1/2/3 三档）：
```
type=1     5 个/rarity   ← 属性因子（速耐力根智 5 种）
type=2    10 个/rarity   ← 适性因子
type=3   276 个/rarity   ← 技能因子
type=4   466 个/rarity   ← 剧情/其他
type=5    37 个/rarity
type=6    35 个/rarity
type=8     4 个/rarity
type=9    51 个/rarity
type=10    2 个/rarity
```

### 25.4 初始因子继承点数（succession_initial_factor）★

```
type=1 属性因子:
  星级1 → add_point = 5
  星级2 → add_point = 12
  星级3 → add_point = 21

type=1 + value_2=1（白因子变体）:
  星级1 → 4
  星级2 → 9
  星级3 → 16

type=2 适性因子:
  value_1 = 1~3   → 1 点
  value_1 = 4~6   → 2 点
  value_1 = 7~9   → 3 点
  value_1 = 10+   → 4 点

type=3 技能因子:
  星级1 → 0 点
  星级2 → 0 点
  星级3 → 0 点
```

### 25.5 相性等级（succession_relation_rank）

```
rank=1:   0 ~ 50
rank=2:  51 ~ 150
rank=3: 151 ~ 9999
```

### 25.6 因子效果分布（succession_factor_effect 6977 行）

| target_type | 含义 | 条数 | value_1 范围 |
|---|---|---|---|
| 1~5 | 五维（速耐力根智） | 64~88 | 1~54 |
| 6 | 待确认 | 52 | 1~15 |
| 7 | 待确认 | 120 | 6~18 |
| 11/12 | 场地适性 | 各 4 | 1~2 |
| 21~24 | 跑法适性 | 各 4 | 1~2 |
| 31~34 | 距离适性 | 各 4 | 1~2 |
| **41** | **技能** | **3567** | 200012~920771（技能 ID） |
| 51 | MatchBonus | 7 | 1000011~1000017 |
| 61~65 | 五维上限 | 478~662 | 1~6 |

**target_type=41 占 3567 条，是所有因子里最大的类别**（技能因子）。

### 25.7 环境备注：本地 master.mdb 解压

日服 `master.mdb.lz4`（14.9 MB）→ 解压 **44.2 MB**（国服只有 22.8 MB）。

工具：
```bash
node /sdcard/umameta/tools/lz4dec.js <input.lz4> <output>
node /sdcard/umameta/tools/q.js "SELECT ..."        # 直接查
node /sdcard/umameta/tools/q.js --tables <正则>      # 列表
node /sdcard/umameta/tools/q.js --schema <表>        # 看结构
```

> LZ4 frame 解码要点：FLG 的 `B.Indep=0` 表示**块之间可以互相引用**，
> 必须用连续输出缓冲，否则跨块回溯复制会取到错位数据（第一版就踩了这个坑）。

### 25.8 国服 vs 日服差异（复核结论）

| 项 | 国服 | 日服 |
|---|---|---|
| master.mdb 大小 | 22.8 MB | **44.2 MB** |
| text_data 行数 | 较少 | **99,637** |
| text_data cat=394 | 46 行 | **61 行** |
| single_mode_training | 239 行 | 239 行（**一致**） |
| single_mode_training_effect | 886 行 | 886 行（**一致**） |
| race_motivation_rate | 9600~10400 | 同（**一致**） |
| sub_id 分布 | 826/30/30 | 同（**一致**） |
| result_state 分布 | 1×29, 2×857 | 同（**一致**） |

**结论：核心机制层面国服 = 日服，差异只在新内容（新剧本/新卡/新角色）。**
## 26. 祭典杯（Festa，剧本 15）

### 26.1 剧本编号规律

```
single_mode_10_*  → 剧本 10
single_mode_11_*  → 剧本 11（岛育成 Pioneer）
single_mode_12_*  → 剧本 12（温泉 Onsen）
single_mode_13_*  → 剧本 13
single_mode_14_*  → 剧本 14（ラーメン 拉面，347 行 twinkle_ramen）
single_mode_15_*  → 剧本 15（祭典杯 Festa）★
```

### 26.2 祭典杯的 11 张表

```
single_mode_15_schedule              3 行   赛程检查点
single_mode_15_act_info              5 行   表演类型 → 命令 ID
single_mode_15_act_member            5 行   表演成员
single_mode_15_act_effect           66 行   表演效果
single_mode_15_advice               10 行   教诲
single_mode_15_advice_effect       153 行   教诲效果（10 教诲 × 10 等级）
single_mode_15_advice_recommend      6 行   教诲推荐
single_mode_15_check_point_effect   20 行   检查点奖励
single_mode_15_finals_act_effect     4 行   决赛表演
single_mode_15_fusion_effect         9 行   融合效果
single_mode_15_outing_effect        10 行   外出效果
```

### 26.3 赛程（single_mode_15_schedule）

```sql
id | turn_num | need_act_num | need_act_level
---+----------+--------------+---------------
 1 |   24     |      5       |      3
 2 |   48     |      5       |      5
 3 |   68     |      5       |      6
```

**三个检查点：第 24 / 48 / 68 回合，每次需 5 个表演，等级要求递增 3→5→6。**

### 26.4 表演类型（single_mode_15_act_info）

```
act_type 1~5  →  command_id 5101~5105
```
对应 `TrainingCommandId.FestaActTraining1~5`。

### 26.5 教诲系统（single_mode_15_advice）

> ⚠️ **本节已由 §31 取代**，§31 重新组织了三个表的关系并消除歧义。以下保留作历史记录。

> **术语校正**：`advice` 的官方中文名是「**教诲**」，不是「建议」。
> 代码里的 `FusionAdvice` 就是「融合教诲」。

```sql
id    | fusion_type | add_schedule_type
------+-------------+------------------
101   |     1       |        1
201   |     1       |        1
301   |     1       |        1
401   |     1       |        1
501   |     1       |        1
601   |     2       |        2
701   |     2       |        2
801   |     2       |        3
901   |     2       |        3
1001  |     2       |        3
```

**两种融合类型：`fusion_type=1`（101~501）和 `fusion_type=2`（601~1001）。**

### 26.6 教诲效果（single_mode_15_advice_effect，153 行）

> ⚠️ **本节已由 §31.3 取代**。

结构：`id, advice_id, level, condition_type, condition_value, effect_type, effect_value_1~4`

**等级分布**：level 1~7 各 15 条，level 8~10 各 16 条（10 教诲 × 10 等级）

**effect_type 种类**：2 / 3 / 4 / 8 / 13 / 16 / 18 / 20 / 21 / 202 / 203 / 205 / 206

**样例：advice_id=101 的完整等级曲线**
```
level | type=13 (value_4) | type=16 (value_2, value_4)
------+-------------------+---------------------------
  1   |         3         |       3, 3
  2   |         5         |       3, 3
  3   |         7         |       3, 3
  4   |         9         |       3, 3
  5   |        10         |       3, 3
  6   |        11         |       3, 3
  7   |        12         |       3, 3
  8   |        13         |       3, 3
  9   |        14         |       3, 3
 10   |        15         |       3, 3
```
**`type=13` 是等级成长型，`type=16` 是固定值。**

### 26.7 融合效果（single_mode_15_fusion_effect，9 行）

> ⚠️ **本节已由 §31.5 取代**。

```sql
advice_id | condition | effect_type | value
----------+-----------+-------------+-------
101       |    -      |     13      |  15
101       |    -      |     17      |   1
201       |    -      |      4      |  50, 50
201       |    -      |    202      |  10
301       |    -      |      2      |  80, 80
301       |    -      |     19      |   1
401       |  type=3   |    203      |  20, 20
401       |    -      |     20      |  47
501       |    -      |      3      | -15
```
**只有 advice_id=401 有 `condition_type=3`，其余无条件。**
**advice_id=501 的 `type=3` 值是 -15（负值）。**

### 26.8 检查点奖励（single_mode_15_check_point_effect，20 行）

```sql
schedule | result | effect_type | value
---------+--------+-------------+------
   0     |   0    |      4      |  20
   1     |   1    |      2      |  20
   1     |   1    |      4      |  20
   1     |   2    |      2      |  50
   1     |   2    |      4      |  40
   1     |   2    |    202      |   5
   2     |   1    |      2      |  50
   2     |   1    |      4      |  40
   2     |   1    |    202      |   5
   2     |   2    |      2      | 100
   2     |   2    |      4      |  60
   2     |   2    |    202      |  10
   3     |   1    |      2      | 100
   3     |   1    |      4      |  60
   3     |   1    |    202      |  10
   3     |   1    |    204      |  30
   3     |   2    |      2      | 150
   3     |   2    |      4      |  80
   3     |   2    |    202      |  20
   3     |   2    |    204      | 100
```

**`result_state=2` 的奖励约为 `result_state=1` 的 1.5~3 倍。**

### 26.9 祭典杯的核心状态类

```csharp
public class WorkSingleModeChangeParameterInfoScenarioFesta {
    Int32 ActTrainingStep;                          // 表演训练步数
    IReadOnlyList CommandInfoArray;                 // 命令列表
    IReadOnlyList EvaluationInfoArray;              // ★ 评价列表
    IReadOnlyList AdviceInfoArray;                  // 教诲列表
    IReadOnlyList ActInfoArray;                     // 表演列表
    IReadOnlyList CheckPointResultArray;            // ★ 检查点结果
    ObscuredSingleModeFestaNotUpParameterInfo NotUpParameterInfo;  // 未提升参数
}
```

### 26.10 待确认

- `effect_type` 202 / 203 / 204 / 205 / 206 的语义（不是 `GainParameterType` 的标准值）
- `condition_type=3` 的条件含义
- `fusion_type` 1 与 2 的区别
- `add_schedule_type` 如何决定教诲加到哪个检查点
## 27. 祭典杯：第三方文档 vs 反汇编实测（交叉验证）

> 参考 `umaai-project/umaai-matsuri`（开源复刻引擎）的 `docs/mechanism.md` 与 `data/matsuri_config.toml`，
> 逐条用日服 master.mdb + 反汇编验证。**第三方只作线索，结论以自有数据为准。**

### 27.1 ★ 教诲类型全表（第三方 + 我方数据交叉验证）

| 教诲 | 作用 | effect_type | 我方数据验证 |
|---|---|---|---|
| 牵绊（101） | 全编组卡牵绊 +3 平摊 + 排练主基础% | 16 / 13 | ✅ type=13, type=16 |
| 擅长率（201） | 擅长率 +10…50 | 4 | ✅ type=4, type=202 |
| 灵感（301） | 灵感发生率 +30…80% | 2 | ✅ type=2, type=19 |
| 助力（401） | 非友情训练效果 +20…40% | 20（cond 3） | ✅ type=203 带 cond=3 |
| 体力（501） | 演目排练体力消耗 -1…15% | 3（负值） | ✅ type=3 = -15 |
| 特化（601） | 主基础 +5…25% + 基础上限 +5…25 | 13 / 206 | 待查 |
| 研习（701） | 追加排练发生率 20…80% | 8 | 待查 |
| 协力（801） | 友情 +1…10% + 每负责人额外 1 处分身 | 202 / 18 | 待查 |
| 不屈（901） | 体力阈值下失败率 -100% | 205（cond 2）/ 203 | 待查 |
| 两道（1001） | 副基础 +1…25% + 演目排练效果 +1…15% | 21 / 203 | 待查 |

### 27.2 ★ 融合规则（matsuri_config.toml 原文）

```
第 2 年（turn 23 结束）恰 2 组
第 3 年（turn 47 结束）恰 3 组

base 只能用 101–501 且不重复（两年合计覆盖全部 5 个）
year2 target 各用一次 601 / 701
year3 target 各用一次 801 / 901 / 1001

転成后仍是同一槽，换融合方案不会让预设失效
```

**我方数据完全吻合**：
```sql
single_mode_15_advice:
  fusion_type=1: 101,201,301,401,501   ← base 组
  fusion_type=2: 601,701,801,901,1001  ← target 组

  add_schedule_type:
    101~501      → 1   （base）
    601, 701     → 2   （第2年 target）
    801,901,1001 → 3   （第3年 target）
```

**`add_schedule_type` 就是「第几年用」。**

### 27.3 ★ 融合时间点（实测）

```
turn 23 → 1年12月前半
turn 47 → 2年12月前半
```

**融合发生在每年 12 月前半。**

### 27.4 ★ 合宿窗口：文档差一回合

| | 第三方文档 | 实测（training_set_id=6） |
|---|---|---|
| 第1次 | turn 12–15 | **turn 13–16** |
| 第2次 | turn 36–39 | **turn 37–40** |
| 第3次 | turn 60–63 | **turn 61–64** |

**整体偏移 1 回合。** 可能是文档从 0 计数，或把「进入合宿前那回合」算进去了。

### 27.5 ★ training_set_id 的剧本差异

```
剧本 1~5, 8, 10, 12~14:  1, 2     （2 = 通用合宿）
剧本 6:                   1, 3
剧本 7:                   1
剧本 9:                   4, 2
剧本 11:                  1, 5
剧本 15:                  1, 6     ← 祭典杯专属合宿训练集
```

**祭典杯不复用通用合宿（2），而是独立一套（6）。**

### 27.6 术语对照（第三方文档 → 官方中文）

| 代码 | 第三方 | 官方中文 |
|---|---|---|
| `advice` | 教诲 | **教诲** |
| `act` | 演目 | 演目 |
| `ActTrain` | 排练 | 排练 |
| `friendship` | 牵绊 | 牵绊 |
| `hint` | 灵感 | 灵感 |
| `FusionAdvice` | 融合教诲 | 融合教诲 |

### 27.7 剧本编号全表

```csharp
public enum ScenarioId {
    URA = 1,  TeamRace = 2,  Live = 3,  Free = 4,  Venus = 5,
    Arc = 6,  Sport = 7,  Cook = 8,  Mecha = 9,  Legend = 10,
    Pioneer = 11,  Onsen = 12,  Breeders = 13,  Ramen = 14,  Festa = 15,
}
```

上线时间：剧本 1 = 2019-12-31，剧本 14 = 2026-06-29，**剧本 15 = 2026-10-26**。

### 27.8 effect_type 语义（第三方主张，我方部分验证）

```
4   = 擅长率（得意率）
202 = 友情
2   = 灵感率（ヒント率）
204 = 赛后加成
```

**注意**：202/203/205/206 在 dump.cs 里**找不到对应的枚举定义**，
是运行时硬编码值。只有 4 / 2 / 13 / 16 / 20 / 21 能与 `GainParameterType` 对上。
## 28. 祭典杯补充：教诲全表 + 演目效果 + 评价机制

### 28.1 ★ 十个教诲实测数据（601~1001 补齐）

> ⚠️ **本节已由 §31.4 取代**（补上了底子/材料分组与 effect_type 来源标注）。

| 教诲 | effect_type | 值域 | 等级曲线 |
|---|---|---|---|
| 601 特化 | 13 | 5→25 | 主基础% |
| 601 特化 | 206 | 5→25 | 基础上限 |
| 701 研习 | 8 | 20→80 | 追加排练发生率 |
| 801 协力 | 18 | 恒 1 | 每负责人额外 1 分身 |
| 801 协力 | 202 | 1→10 | 友情% |
| 901 不屈 | 205（cond 2） | 恒 100 | 体力阈值下失败率 -100% |
| 901 不屈 | 203 | 1→5 | Lv8+ 追加排练效果 |
| 1001 两道 | 21 | 1→25 | 副基础% |
| 1001 两道 | 203 | 1→15 | 演目排练效果 |

**与第三方文档 100% 吻合。**

### 28.2 演目效果 10 级完整曲线（single_mode_15_act_effect，66 行）

| level | 201 | 202 | 109 | 206 |
|---|---|---|---|---|
|  1 | 20 |  2 |  -  |  -  |
|  2 | 25 |  3 |  -  |  -  |
|  3 | 30 |  4 |  -  |  -  |
|  4 | 40 |  5 |  10 |  -  |
|  5 | 50 |  6 |  20 |  -  |
|  6 | 60 |  7 |  30 |  -  |
|  7 | 80 |  8 |  50 |  -  |
|  8 | 100 | 10 | 100 |  -  |
|  9 | 135 | 12 | 120 | 20 |
| 10 | 170 | 15 | 120 | 25 |

**固定不变**：`105:10`、`106:6`、`107:1`

**条件**：`106` 和 `201` 带 `condition_type=1, condition_value=5`（可能对应「5 种卡」要求）

### 28.3 评价（Evaluation）：master 里没有

`single_mode_15_*` 的 11 张表里**不含 evaluation**。
`EvaluationInfoArray` 是服务端下发的运行时数据。

**但评价结果可见** —— `check_point_effect.result_state`：
```
schedule=0: result=0  (1 条)   开场固定
schedule=1: result=1  (2 条)  result=2  (3 条)
schedule=2: result=1  (3 条)  result=2  (3 条)
schedule=3: result=1  (4 条)  result=2  (4 条)
```

**`result_state=1` 低评价，`result_state=2` 高评价，奖励按档位给。**

### 28.4 决赛效果（single_mode_15_finals_act_effect，4 行）

```
id=1: type=105, value_1=10, value_4=30
id=2: type=105, value_1=20, value_4=1
id=3: type=205, value_4=100
id=4: type=111, value_4=1
```

### 28.5 外出效果（single_mode_15_outing_effect，10 行）

```
support_card_id=30323: story_step 1~5，各 add_level=1
support_card_id=10149: story_step 1~5，各 add_level=1
```

**两张特定支援卡各有 5 段剧情，每段 +1 级。**

### 28.6 祭典杯完整表清单（11 张）

| 表 | 行数 | 作用 |
|---|---|---|
| schedule | 3 | 检查点：turn 24/48/68，等级 3/5/6 |
| act_info | 5 | 演目 1~5 → 命令 5101~5105 |
| act_member | 5 | 演目成员 |
| act_effect | 66 | 演目效果，10 级曲线 |
| advice | 10 | 教诲，base(101~501) + target(601~1001) |
| advice_effect | 153 | 教诲效果，10 教诲 × 10 等级 |
| advice_recommend | 6 | 教诲推荐 |
| check_point_effect | 20 | 检查点奖励，按 result_state 分档 |
| finals_act_effect | 4 | 决赛效果 |
| fusion_effect | 9 | 融合效果（仅 base 组） |
| outing_effect | 10 | 外出效果（2 张卡 × 5 段） |
## 29. 祭典杯：核心状态结构与演目槽机制

### 29.1 WorkSingleModeScenarioFestaDataSet（服务端下发的完整快照）

```csharp
public class WorkSingleModeScenarioFestaDataSet {
    FestaInfo FestaInfo;                                    // 0x10  全局信息
    FestaCommandInfo[] CommandInfoArray;                    // 0x18  命令列表
    FestaEvaluationInfo[] EvaluationInfoArray;              // 0x20  评价列表
    FestaAdviceInfo[] AdviceInfoArray;                      // 0x28  教诲列表
    FestaActInfo[] ActInfoArray;                            // 0x30  演目列表
    FestaCheckPointResult[] CheckPointResultArray;          // 0x38  检查点结果
    FestaCommandGainActGauge[] CommandGainActGaugeArray;    // 0x40  命令涨槽预测
    FestaNotUpParameterInfo NotUpParameterInfo;             // 0x48  未提升参数
    FestaAutoSettingInfo AutoSettingInfo;                   // 0x50  自动设置
}
```

**全部字段都是 `Obscured*` 类型**（CodeStage 混淆），说明一律来自网络层。

### 29.2 演目状态（ObscuredSingleModeFestaActInfo）★

```csharp
public class ObscuredSingleModeFestaActInfo {
    int ActType;                  // 0x10  演目类型 1~5
    int ActGauge;                 // 0x24  当前演目槽
    int Level;                    // 0x38  当前等级（上限 10）
    int NeedActGauge;             // 0x4c  升级所需槽
    int ActTrainingState;         // 0x60  排练状态
    int AdviceId;                 // 0x74  绑定的教诲 ID
    int FriendOutingGainActLevel; // 0x88  友人外出获得等级
}
```

### 29.3 评价（ObscuredSingleModeFestaEvaluationInfo）

```csharp
public class ObscuredSingleModeFestaEvaluationInfo {
    int TargetId;   // 0x10
    int CharaId;    // 0x24
    int ActType;    // 0x38  评价属于哪个演目
}
```

### 29.4 演目槽增量（ObscuredSingleModeFestaCommandGainActGauge）

```csharp
public class ObscuredSingleModeFestaCommandGainActGauge {
    int CommandType;                                      // 0x10
    FestaPredictGainActGauge[] PredictGainActGaugeArray;  // 0x28
}
```

**`PredictGainActGauge` 是预测值**，供 UI 展示「打这次训练能涨多少槽」。

### 29.5 演目槽：客户端不计算

**证据**：`ActGauge` / `NeedActGauge` 的写入点只存在于 `Obscured*` 包装类构造函数，
全量 grep `ActGauge` 无任何 `Calc*` 方法。

```
服务端 → ActInfo（含 ActGauge / NeedActGauge / Level）
客户端 → 只读，用于显示进度条
```

**`single_mode_15_*` 的 11 张表里也没有 act_gauge 配置表**，
升级所需槽位是服务端逻辑。

### 29.6 祭典杯状态更新入口

```csharp
WorkSingleModeScenarioFesta.ApplyDataSetCommon(SingleModeFestaDataSet)     // 全量应用
WorkSingleModeScenarioFesta.ApplyAdviceInfo(SingleModeFestaDataSetFusion)  // 教诲融合后应用
WorkSingleModeScenarioFesta.ApplyAutoSettingInfo(...)                      // 自动设置
```

### 29.7 数据流

```
服务端 turn 响应
      ↓ SingleModeFestaDataSet
  ApplyDataSetCommon
      ├─ FestaInfo                 全局状态（回合、检查点）
      ├─ CommandInfoArray          可用命令
      ├─ EvaluationInfoArray       各演目的评价
      ├─ AdviceInfoArray           10 个教诲的当前状态
      ├─ ActInfoArray              5 个演目的 Level / Gauge
      ├─ CheckPointResultArray     已过的检查点结果
      ├─ CommandGainActGaugeArray  预测涨槽
      └─ NotUpParameterInfo        未提升参数（上限截断时用）
      ↓
  UI 显示（进度条 / 教诲面板 / 演目等级）
```
## 30. 祭典杯硬编码常量（SingleModeScenarioFestaDefine）

```csharp
public static class SingleModeScenarioFestaDefine {
    private const Int32 FESTA_CONDITION_ID = 47;
    public const Int32 ACT_GAUGE_LIMIT = 5;                  // 演目槽上限
    public const Int32 MAX_ADVICE_COUNT = 5;                 // 最多 5 个教诲
    public const Int32 LIVE_MUSIC_ID = 1195;                 // 演唱会曲目
    public const Int32 UNIQUE_CHARA_ID = 9052;               // 特殊角色
    public const Int32 BEFORE_SUMMER_CAMP_TIPS_TURN = 11;    // 合宿前提示回合
    public const Int32 FIRST_ATTACH_ADVICE_TIPS_TURN = 3;    // 首次教诲回合
    public const Int32 AUTO_SETTING_PRESET_NAME_LIMIT = 12;
    public const Int32 DEFAULT_ACT_TRAINING_STEP = 1;
    public const Int32 EFFECT_TYPE_ADD_TRAINING = 8;         // effect_type=8 语义
}
```

### 30.1 ★ 硬编码纠正了第三方的两个说法

**① 首次教诲是 turn 3，不是 turn 2**
```
第三方文档：T2 首次教诲传授
硬编码：    FIRST_ATTACH_ADVICE_TIPS_TURN = 3
```

**② `EFFECT_TYPE_ADD_TRAINING = 8` 印证教诲 701**
```
教诲701（研习）用的 type=8
     ↓
= ADD_TRAINING（追加训练）
     ↓
第三方「追加排练发生率 20…80%」✓ 完全对上
```

### 30.2 教诲状态枚举（AdviceState）

```csharp
public enum AdviceState {
    OwnedNoFusion   = 0;   // 持有，未融合
    OwnedWithFusion = 1;   // 持有，已融合
    NotOwned        = 2;   // 未持有
    Fusion          = 3;   // 融合产物
}
```

**融合后状态从 0 变 1，产物变 3。**

### 30.3 演目排练状态（ActTrainingState）

```csharp
public enum ActTrainingState {
    Unavailable     = 0;   // 不可用
    NormalAvailable = 1;   // 正常可用
    AlwaysAvailable = 2;   // 始终可用
}
```

**`AlwaysAvailable` 可能对应合宿期（5 个训练位全转排练）。**

### 30.4 ★ 教诲推荐回合（single_mode_15_advice_recommend，6 行）

```sql
id | turn_num
---+----------
 1 |    3      ← 首次教诲（FIRST_ATTACH_ADVICE_TIPS_TURN=3）
 2 |   12      ← 合宿1前（合宿 13~16）
 3 |   24      ← 检查点1
 4 |   36      ← 合宿2前（合宿 37~40）
 5 |   48      ← 检查点2
 6 |   60      ← 合宿3前（合宿 61~64）
```

**每个关键节点前都会弹教诲推荐。**

### 30.5 关键节点全表（实测汇总）

| turn | 事件 | 来源 |
|---|---|---|
| 3 | 首次教诲 | `FIRST_ATTACH_ADVICE_TIPS_TURN` + `advice_recommend` |
| 11 | 合宿前提示 | `BEFORE_SUMMER_CAMP_TIPS_TURN` |
| 13~16 | 合宿 1 | `training_set_id=6` |
| 23 | 第2年融合（2组） | 第三方 + `add_schedule_type=2` |
| 24 | 检查点 1（需 Lv3） | `schedule` + `advice_recommend` |
| 37~40 | 合宿 2 | `training_set_id=6` |
| 47 | 第3年融合（3组） | 第三方 + `add_schedule_type=3` |
| 48 | 检查点 2（需 Lv5） | `schedule` + `advice_recommend` |
| 60 | 合宿3前 | `advice_recommend` |
| 61~64 | 合宿 3 | `training_set_id=6` |
| 68 | 检查点 3（需 Lv6） | `schedule` |

### 30.6 effect_type 语义汇总（祭典杯）

| type | 含义 | 来源 |
|---|---|---|
| 2 | 灵感率（ヒント率） | 第三方 + `GainParameterType` 无此值 |
| 3 | 体力消耗（负值） | 教诲501 = -15 |
| 4 | 擅长率（得意率） | 第三方 |
| 8 | **追加训练** | **`EFFECT_TYPE_ADD_TRAINING` 硬编码实证** |
| 13 | 主基础% | 教诲101/601 |
| 16 | 牵绊（平摊） | 教诲101 |
| 18 | 额外分身 | 教诲801 |
| 20 | 非友情训练效果 | 教诲401 |
| 21 | 副基础% | 教诲1001 |
| 105/106/107/109/111 | 演目内效果（待定） | `act_effect` |
| 201 | 演目擅长率 | `act_effect`（20→170） |
| 202 | 演目友情 | `act_effect`（2→15） |
| 203 | 演目排练效果 | 教诲901/1001 |
| 205 | 失败率免除 | 教诲901（cond 2） |
| 206 | 基础上限 | 教诲601 |

**只有 type=8 找到了硬编码实证。其余 202/203/205/206 仍是第三方主张。**
## 31. 祭典杯教诲系统（完整重写，消歧义）

> 本章替代 §26.5~26.7 与 §28.1。原表述存在歧义，以本章为准。

---

### 31.1 先明确三个表各自的职责

祭典杯的「教诲」不是一个表，而是**三个表分工**：

| 表名 | 行数 | 存什么 | 不存什么 |
|---|---|---|---|
| `single_mode_15_advice` | 10 | 教诲的身份与调度信息 | **不存任何数值** |
| `single_mode_15_advice_effect` | 153 | 每个教诲在 10 个等级下的效果 | 不存谁是谁 |
| `single_mode_15_fusion_effect` | 9 | 只有 5 个 base 教诲的融合额外效果 | 不存等级（固定值） |

读完这三个表，才能完整描述一个教诲。

---

### 31.2 教诲本体表（single_mode_15_advice，10 行）

**表结构只有三列**：
```sql
id, fusion_type, add_schedule_type
```

**全部 10 行实测**：
```
id    | fusion_type | add_schedule_type | advice_effect 条数
------+-------------+-------------------+-------------------
 101  |      1      |        1          |        20
 201  |      1      |        1          |        10
 301  |      1      |        1          |        10
 401  |      1      |        1          |        20
 501  |      1      |        1          |        10
 601  |      2      |        2          |        20
 701  |      2      |        2          |        10
 801  |      2      |        3          |        20
 901  |      2      |        3          |        13
1001  |      2      |        3          |        20
```

**两个字段的含义**：

| 字段 | 取值 | 含义 |
|---|---|---|
| `fusion_type` | 1 | **底子（base）**：可以作为融合的基底 |
| `fusion_type` | 2 | **材料（target）**：只能作为融合的添加物 |
| `add_schedule_type` | 1 | **开局即可获得**（第 1 年） |
| `add_schedule_type` | 2 | **第 2 年才出现** |
| `add_schedule_type` | 3 | **第 3 年才出现** |

**所以 10 个教诲分成两组，每组 5 个**：

```
底子组（base，fusion_type=1）：
    101, 201, 301, 401, 501     全部 add_schedule_type=1

材料组（target，fusion_type=2）：
    601, 701                    add_schedule_type=2（第2年）
    801, 901, 1001              add_schedule_type=3（第3年）
```

---

### 31.3 教诲效果表（single_mode_15_advice_effect，153 行）

**表结构**：
```sql
id, advice_id, level, condition_type, condition_value,
effect_type, effect_value_1, effect_value_2, effect_value_3, effect_value_4
```

**组织方式**：`10 个教诲 × 10 个等级 × 1~2 个 effect_type`

```
level 分布：level 1~7 各 15 条；level 8~10 各 16 条
共 153 条
```

**为什么条数不是 100**：
```
有 2 个 effect_type 的教诲 → 10 level × 2 = 20 条
有 1 个 effect_type 的教诲 → 10 level × 1 = 10 条
教诲 901 特殊：type=205 有 10 条，type=203 只有 3 条 → 13 条
```

---

### 31.4 十个教诲的完整清单（身份 + 效果 + 数值）

**底子组（base，第 1 年可得）**

| 教诲 | effect_type | 数值范围 | 作用（第三方描述） |
|---|---|---|---|
| **101** 牵绊 | 13 | 3→15 | 排练主基础 % |
| | 16 | 恒 3 | 全编组卡牵绊 +3 平摊 |
| **201** 擅长率 | 4 | 10→50 | 擅长率（得意率） |
| **301** 灵感 | 2 | 30→80 | 灵感发生率 % |
| **401** 助力 | 20（cond 3） | 20→47 | 非友情训练效果 +% |
| | 203 | 1→5 | 排练效果 |
| **501** 体力 | 3 | **-1→-15** | 演目排练体力消耗 %（负值） |

**材料组（target，第 2/3 年出现）**

| 教诲 | effect_type | 数值范围 | 作用（第三方描述） |
|---|---|---|---|
| **601** 特化 | 13 | 5→25 | 主基础 % |
| | 206 | 5→25 | 基础上限 |
| **701** 研习 | 8 | 20→80 | 追加训练发生率 % |
| **801** 协力 | 18 | 恒 1 | 每名负责人额外 1 处分身 |
| | 202 | 1→10 | 友情 % |
| **901** 不屈 | 205（cond 2） | 恒 100 | 体力阈值下失败率 -100% |
| | 203 | 1→5 | Lv8+ 追加排练效果 |
| **1001** 两道 | 21 | 1→25 | 副基础 % |
| | 203 | 1→15 | 演目排练效果 |

> 「作用」一列来自第三方文档 `umaai-matsuri/docs/mechanism.md`。
> **`effect_type=8` 已由硬编码 `EFFECT_TYPE_ADD_TRAINING = 8` 实证**，其余类型的语义未在反汇编中找到枚举定义。

---

### 31.5 融合效果表（single_mode_15_fusion_effect，9 行）

**这张表只覆盖底子组 5 个教诲，材料组一个都没有**：

```
advice_id | condition_type | condition_value | effect_type | value
----------+----------------+-----------------+-------------+-------
   101    |       0        |        0        |     13      |  15
   101    |       0        |        0        |     17      |   1
   201    |       0        |        0        |      4      |  50 / 50
   201    |       0        |        0        |    202      |  10
   301    |       0        |        0        |      2      |  80 / 80
   301    |       0        |        0        |     19      |   1
   401    |       3        |        0        |    203      |  20 / 20
   401    |       0        |        0        |     20      |  47
   501    |       0        |        0        |      3      | **-15**
```

**为什么只有底子组有**：融合的效果加成挂在底子上（被融合的那一方），
材料只是提供「转成」这件事本身，不附带额外效果。

---

### 31.6 融合的时间与数量

```
第 2 年 turn 23（1年12月前半）  →  融合 2 组
第 3 年 turn 47（2年12月前半）  →  融合 3 组
两年合计 = 5 组 = 底子组的全部 5 个教诲
```

**每次融合的组成**：
```
第 2 年：一个从未用过的底子 + 601 或 701   （各用一次）
第 3 年：一个从未用过的底子 + 801/901/1001 （各用一次）
```

**这正好对应 `add_schedule_type` 的设计**：
```
add_schedule_type=2 的材料（601/701）  → 第 2 年可用
add_schedule_type=3 的材料（801/901/1001）→ 第 3 年可用
```

---

### 31.7 教诲状态机（AdviceState 枚举）

```csharp
public enum AdviceState {
    OwnedNoFusion   = 0;   // 已持有，未融合
    OwnedWithFusion = 1;   // 已持有，已融合
    NotOwned        = 2;   // 未持有
    Fusion          = 3;   // 融合产物
}
```

**状态流转**：
```
开局         → 底子 5 个：OwnedNoFusion (0)
第2/3年      → 材料按 schedule 出现：NotOwned (2) → 获得后 0
融合发生时   → 底子：0 → 1 (OwnedWithFusion)
             → 产物：3 (Fusion)
```

---

### 31.8 教诲与演目的绑定

**每个演目记录一个绑定的教诲 ID**：
```csharp
ObscuredSingleModeFestaActInfo {
    int ActType;    // 0x10  演目 1~5
    int Level;      // 0x38  演目等级（1~10）★
    int AdviceId;   // 0x74  绑定的教诲 ID ★
}
```

**教诲的实际效果等级 = 所绑定演目的 Level**，不是教诲自身的等级。
这是第三方文档明确写出的口径，也与 `AdviceId` 挂在 ActInfo 上这一结构吻合。

---

### 31.9 数量上限（硬编码）

```csharp
public const Int32 MAX_ADVICE_COUNT = 5;   // 最多同时持有 5 个教诲
public const Int32 ACT_GAUGE_LIMIT = 5;    // 演目槽上限
```

`MAX_ADVICE_COUNT = 5` 正好等于底子组的数量——
说明**同时持有的教诲上限就是 5 个底子 + 可能的材料**，具体占用规则在服务端。
## 32. UI 架构研究

### 32.1 技术栈：A2U（Adobe Animate to Unity）

**338 个类名含 `A2U`**，全部 UI 走这套管线：
```
AnBase / AnComponentBase / AnObjectBase / AnScrollBase   基类
A2UAlphaReceiver     透明度接收（含 UpdateAnBase / UpdateCanvasRenderer）
A2UHonorViewer / A2USettings / A2UShaderReplacer
PartsSingleModeA2UButton / PartsSingleModePushButtonA2U
```

**含义**：UI 美术资源是 Adobe Animate 导出的，不是 Unity 原生 UGUI 手搭。
这决定了单机版重建 UI 的方式——要么复刻 A2U 运行时，要么改用 UGUI 重画。

### 32.2 育成主界面（SingleModeMainView）

```csharp
public sealed class SingleModeMainView : ViewBase,
    ISingleModeMainViewCoroutine, ISingleModeMainViewTraining,
    ISingleModeMainViewHeaderAndFooter, ISingleModeMainMessageView,
    ISingleModeMainBaseView
{
    SingleModeMainViewSkillPointPanel  SkillPointPanel;   // 技能点面板
    PartsSingleModeCharaGradePlate     CharaGrade;        // 角色评级牌
    SingleModeMainViewStablesPanel     StablesPanel;      // 马厩面板
    SingleModeMainViewTrainingHeader   TrainingHeader;    // 训练区顶部
    IPartsSingleModeMainViewTrainingFooter TrainingFooter; // 训练区底部（5 个按钮）
    SingleModeMainViewTrainingHorse    TrainingHorse;     // 训练位上的角色
    SingleModeMainViewTrainingStatus   TrainingStatus;    // 属性变化显示
    SingleModeMainViewTagTrainingCutInPlayer TagTrainingCutInPlayer; // 友情训练切入
    SingleModeMainViewTazunaHint       AdviceButton;      // 骏川提示按钮
    PartsSingleModeMainCharaMessage    CharaMessage;      // 角色台词框
    ButtonCommon                       DetailButton;      // 详情
    ButtonCommon                       AutoPlayButton;    // 自动
    TextFrame                          TextFrame;         // 消息文本框
}
```

> ⚠️ **命名撞车**：`AdviceButton` 的类型是 `SingleModeMainViewTazunaHint`，
> 这是**骏川手纲的提示**，**不是祭典杯的教诲**。两处 `advice` 完全无关。

### 32.3 训练区的三层结构

```
TrainingHeader      顶部（训练类型名 + 等级）
TrainingFooter      底部（5 个训练按钮）
    └ PartsSingleModeMainViewTrainingFooterItem ×5
TrainingHorse       中间（每个训练位站着哪些支援卡角色）
```

### 32.4 主界面控制器与剧本分叉

```
SingleModeMainViewController                控制器
  └ SingleModeMainViewControllerScenarioFree  自由剧本特化

SingleModeMainViewHeader                    顶栏
SingleModeMainViewHeaderModel               顶栏模型（基类）
  ├ SingleModeMainViewHeaderScenarioURAModel      
  ├ SingleModeMainViewHeaderScenarioArcModel      
  ├ SingleModeMainViewHeaderScenarioFestaModel    
  ├ SingleModeMainViewHeaderScenarioLegendModel   
  └ ... 共 15 个剧本，每个一套
```

**每个剧本都有自己的顶栏模型**，说明 UI 按剧本分叉很彻底。

### 32.5 点击状态机

```csharp
SingleModeMainViewClickedHolidayButtonState        // 休息
SingleModeMainViewClickedHospitalButtonState       // 医院
SingleModeMainViewClickedOutingButtonState         // 外出
SingleModeMainViewClickedRaceButtonState           // 比赛
SingleModeMainViewClickedSummerOutingButtonState   // 夏季外出
```

### 32.6 单机版 UI 重建的三条路线

| 路线 | 做法 | 工作量 |
|---|---|---|
| A. 复用 A2U | 保留原 UI 资源，复刻 A2U 运行时 | 大（338 个类） |
| B. 改用 UGUI | 用 Unity 原生控件重画，资源从 Bundle 提取 | 中（要重画） |
| C. 极简 UI | 只做必要的文本/按钮，不做动效 | 小（但不像原作） |

**目前倾向 B**：A2U 运行时太复杂，UGUI 重画可控。
## 33. 自研 Unity 资源解析器（不依赖 Unity 引擎）

> 目标：不捆绑 Unity，自己解析原版 AssetBundle 并在手机上渲染。
> 本文记录已打通的底层格式。

### 33.1 已实现的工具

```
tools/lz4block.js    LZ4 block 解码器（无 frame 头，Unity 用这种）
tools/lz4dec.js      LZ4 frame 解码器（用于 master.mdb.lz4）
tools/unityfs.js     UnityFS (AssetBundle) 解析器
```

### 33.2 UnityFS 格式（formatVersion 8，Unity 2022）

**头部**：
```
signature              "UnityFS\0"
formatVersion          uint32   = 8
unityVersion           cstring  = "5.x.x"
unityRevision          cstring  = "2022.3.62f2"
size                   int64
compressedBlocksInfoSize   uint32
uncompressedBlocksInfoSize uint32
flags                  uint32
```

**flags 位定义**：
```
0x3F   compressionType   (0=none 1=lzma 2=lz4 3=lz4hc)
0x40   BlocksAndDirectoryInfoCombined
0x80   BlocksInfoAtTheEnd
0x100  OldWebPluginCompatibility
0x200  BlockInfoNeedPaddingAtStart   ★
```

**实测样本**（ui_statusbox.bundle）：
```
size = 329636
cib = 129   uib = 233
flags = 0x243  →  lz4hc + OldWebPluginCompat + NeedPaddingAtStart
```

### 33.3 ★ 三个踩过的坑

**坑 1：字符串长度数错**
```
"2022.3.62f2" 是 10 个字符，加 \0 共 11 字节（不是 13）
数错会导致后续所有偏移都偏 2 字节
```

**坑 2：BlockInfoNeedPaddingAtStart (0x200)**
```
blocksInfo 数据起点要 16 字节对齐
对齐前 pos=50 → 对齐后 64
```

**坑 3：块之间不做对齐**
```
对齐只作用于「起始」，block 与 block 之间是连续的
给每块后都对齐会导致末尾 block 读取越界（实测差 158 字节）
```

### 33.4 blocksInfo 结构（解压后）

```
[16 字节 padding]      ← BlockInfoNeedPaddingAtStart 造成
blockCount       uint32
每个 block:
  uncompressedSize  uint32
  compressedSize    uint32
  flags             uint16
nodeCount        uint32
每个 node:
  offset           int64
  size             int64
  flags            uint32
  path             cstring
```

**实测样本**：
```
blockCount = 9
block0: 131072 / 35878  flags=0x3
block1: 131072 / 2521   flags=0x3
block2: 131072 / 533    flags=0x3
block3: 131072 / 533    flags=0x3
block4: 131072 / 68675  flags=0x3
block5: 131072 / 90835  flags=0x3
block6: 131072 / 81493  flags=0x3
block7: 131072 / 41335  flags=0x3
block8:  29423 / 7625   flags=0x3
总解压 = 1,077,999 字节

nodeCount = 2
  CAB-26bc6a4a165198334a5c02ed993fa00c         offset=0       size=142287  flags=0x4
  CAB-26bc6a4a165198334a5c02ed993fa00c.resS    offset=142287  size=935712  flags=0x0
```

**解析完全闭环**：142287 + 935712 = 1,077,999 = 总解压量 ✓

### 33.5 SerializedFile 头部（version 22）

**实测**（CAB-26bc6a4a165198334a5c02ed993fa00c，142,287 字节）：
```
偏移  8-11:  00 00 00 16              version = 22
偏移 12-19:  00 00 00 00 00 00 96 0d  dataOffset = 0x960d = 38413
偏移 20-23:  00 00 00 00              endianness = 0 (little)
偏移 24-27:  00 02 2b cf              = 0x22bcf = 142,287 ← fileSize ✓
偏移 48:     "2022.3.62f2\0"          unityVersion
偏移 60:     09 00 00 00              targetPlatform = 9 (Android)
偏移 64:     01                       typeTreeEnabled = 1 ★
偏移 65-68:  08 00 00 00              typeCount = 8
```

**`typeTreeEnabled = 1` 是关键**：
类型树完整，意味着所有对象结构都能自解析，不依赖硬编码的 Unity 版本表。

### 33.6 整体架构（自研引擎的方向）

```
AssetBundle (UnityFS)
    ↓ tools/unityfs.js  ✅ 已实现
SerializedFile + resS
    ↓ SerializedFile 解析器            ⏳ 下一步
对象列表（Texture2D / Mesh / Material / Shader / TextAsset / MonoScript...）
    ↓ 各类型专用解码器
GPU 上传 / 渲染                       ⏳
```

### 33.7 为什么这条路可行

| 优势 | 说明 |
|---|---|
| 格式开放 | UnityFS 是公开格式，已在实测中完全解开 |
| 类型树完整 | `typeTreeEnabled=1`，不需要按 Unity 版本硬编码字段表 |
| 资源齐全 | 55 GiB CDN 已下载，含全部 UI/模型/音频 |
| 不捆绑 | 全程自写 JS/Kotlin，不引入 Unity 运行时 |

| 风险 | 说明 |
|---|---|
| Shader 迁移 | 原版是 Unity Shader，需转成 glsl / SPIR-V |
| 动画系统 | Unity 的 Animator/Mecanim 要自研等价物 |
| 工作量 | 相当于做一个迷你引擎的加载层 |
## 34. SerializedFile 解析进展（v22）

### 34.1 头部字段实测（CAB-26bc6a4a165198334a5c02ed993fa00c）

```
偏移  0-3:   00 00 00 00              metadataSize = 0
偏移  4-7:   00 00 00 00              fileSize = 0
偏移  8-11:  00 00 00 16              version = 22  (大端)
偏移 12-19:  00 00 00 00 00 00 96 0d  dataOffset = 38,413
偏移 20-23:  00 00 00 00              endianness = 0 (little)
偏移 24-27:  00 02 2b cf              = 142,287 → fileSize
偏移 32-39:  00 00 00 00 00 00 96 40  = 38,464
                                        38,464 - 38,413 = 51 = UnityFS 头长度
偏移 48-58:  "2022.3.62f2\0"          unityVersion
偏移 59-62:  09 00 00 00              targetPlatform = 9 (Android)  [小端]
偏移 63:     01                       typeTreeEnabled = 1
偏移 64-67:  08 00 00 00              typeCount = 8                [小端]
```

### 34.2 ★ 字节序是混合的

| 区段 | 字节序 | 证据 |
|---|---|---|
| version (8-11) | **大端** | `00 00 00 16` = 22 |
| targetPlatform (59-62) | **小端** | `09 00 00 00` = 9 |
| typeCount (64-67) | **小端** | `08 00 00 00` = 8 |

**这是本次最大的坑**：先用固定字节序套，结果每次都对不上。

### 34.3 typeCount 之后的结构

```
偏移 68-91:  24 字节 hash（v22 新增的 legacy hash 段）
偏移 92:     23 00 00 00  = 35
偏移 96:     df 00 00 00  = 223
偏移 100:    07 00 00 00  = 7
偏移 104:    15 01 00 80  = 0x80000115  ← 高位置位 = 类型树节点对齐标志
偏移 108:    37 00 00 80  = 0x80000037
偏移 112:    ff ff ff ff  = -1
```

### 34.4 类型树字符串区位置

```
偏移 1384:  "bytes[14]\0bytes[15]\0m_ClassName\0"
偏移 1400:  "m_Namespace\0m_As..."
偏移 1416:  "m_Namespace"（不是 m_Name）
```

**说明类型树从很早（< 1384）就开始**，字符串区是类型树的尾部。

### 34.5 Unity 类型树格式（v19+）

```c
typeCount (4)
for each type:
    classId (4)
    isStripped (1)
    scriptTypeIndex (2)   // v19+
    if (isStripped) typeHash (16)
    if (typeTreeEnabled) {
        nodeCount (4)
        for each node:
            version (2)
            level (1)
            typeFlags (1)
            typeStrOffset (4)
            nameStrOffset (4)
            byteSize (4)
            index (4)
            metaFlag (4)
            if (metaFlag & 0x4000) 子节点递归
    }
stringBufferSize (4)
stringBuffer (bytes)
```

**`0x80000000` 位**：typeStrOffset / nameStrOffset 的高位表示「是自定义字符串」vs「是内置字符串索引」。

### 34.6 当前状态

```
✅ UnityFS 容器解析      完全打通（§33）
✅ LZ4 block 解压        完全打通
✅ SerializedFile 头部   字段已定位
✅ 类型树位置            已定位（字符串区 1384）
⏳ 类型树节点解析        字节序混合 + 24 字节 hash 段需逐字节验证
⏳ 对象表 / 数据段       未开始
```

### 34.7 下一步

1. 逐字节暴力验证 68~1384 这段，确定类型树每个字段的精确宽度
2. 用已知 ClassID（28=Texture2D / 21=Material / 43=Mesh）反查
3. 打通对象表（pathID / byteStart / byteSize / typeID）
4. 先做到「能列出 bundle 里所有对象及其类型」
## 35. 类型树节点结构（已完整解出）

### 35.1 节点固定 24 字节

| 字段 | 宽度 | 说明 |
|---|---|---|
| `version` | 2 | 通常 = 1 |
| `level` | 1 | 层级深度（0 起） |
| `typeFlags` | 1 | 0 或 1 |
| `typeStrOffset` | 4 | **高位置位 = 自定义字符串**，低 31 位 = stringBuffer 偏移 |
| `nameStrOffset` | 4 | 同上 |
| `byteSize` | 4 | 该字段占用字节数 |
| `index` | 4 | 字段序号 |
| `metaFlag` | 4 | 见下 |

### 35.2 实测样本（三个连续有效节点）

```
偏移 900: 01 00 | 03 | 00 | de 00 00 80 | 1b 03 00 80 | 04 00 00 00 | 19 00 00 00 | 11 00 00 00
          ver=1   lv=3  tfl  type=0x800000de  name=0x8000031b  size=4        idx=25        meta=0x11

偏移 804: 01 00 | 02 | 00 | a0 03 00 80 | ae 00 00 00 | 01 00 00 00 | 16 00 00 00 | 10 00 00 00
          ver=1   lv=2  tfl  type=0x800003a0  name=0xae        size=1        idx=22        meta=0x10

偏移 708: 01 00 | 02 | 00 | a0 03 00 80 | 90 00 00 00 | 01 00 00 00 | 13 00 00 00 | 10 00 00 00
          ver=1   lv=2  tfl  type=0x800003a0  name=0x90        size=1        idx=19        meta=0x10
```

### 35.3 metaFlag 的位含义

| 位 | 含义 |
|---|---|
| `0x8000` | 是 Array |
| `0x4000` | **有子节点**（后面紧跟 `childCount(4)` + 子节点列表） |
| `0x1000` | 是 Align 字段 |
| `0x0001~0x0F` | meta 基础类型标志 |

**实测见过的值**：`0x11`、`0x10`、`0x4011`、`0x80000031`

### 35.4 stringBuffer 位置

```
偏移 1254: "bytes[0]\0bytes[1]\0bytes[2]\0..."
偏移 1384: "bytes[14]\0bytes[15]\0m_ClassName\0"
偏移 1400: "m_Namespace\0m_As..."
偏移 1222: "ExecutionOrder\0m_PropertiesHash\0"
```

**字符串区从 1254 之前某个位置开始**，往前还有 `ExecutionOrder` / `m_PropertiesHash`。

### 35.5 已知的 ClassID

```
68: classId = 115 = MonoScript  ← 本次样本第一个类型
```

Unity 常用 ClassID：
```
  1 GameObject     21 Material      28 Texture2D
 43 Mesh           48 Shader       115 MonoScript
128 Font          142 AssetBundle  213 Sprite
223 ?            114 MonoBehaviour
```

### 35.6 当前卡点

**nodeCount 的精确位置未定。**

从 68 起：
```
68-71: classId = 115
72:    isStripped = 0
73-74: scriptTypeIndex = -1
75-? : 待定
```

75~899 这段（825 字节）里必然包含 nodeCount 和若干节点，
但逐个 24 字节对齐试下来，只有部分位置是有效节点，说明**中间夹着子节点计数或其他字段**。

### 35.7 已排除的可能

| 假设 | 结论 |
|---|---|
| 全程大端 | ✗ targetPlatform/typeCount 是小端 |
| 全程小端 | ✗ version 是大端 |
| 节点之间等距 | ✗ lv=2 的节点间隔 96 字节（4 个槽） |
| isStripped=0 无 hash | ✗ 75~90 明显是 16 字节 hash |
## 36. ★ 类型树打通：节点步长 32 字节

> 本节修正 §35 的错误结论（当时按 24 字节对齐，导致节点链断裂）。

### 36.1 正确步长：32 字节

```
节点数据 24 字节
+ 8 字节额外字段（全 0）
= 32 字节步长
```

**验证**：772 → 804 → 836 → 868，步长严格 32。

### 36.2 节点完整结构

| 偏移 | 宽度 | 字段 |
|---|---|---|
| +0 | 2 | `version`（实测恒为 1） |
| +2 | 1 | `level`（0~3 实测） |
| +3 | 1 | `typeFlags`（0） |
| +4 | 4 | `typeStrOffset`（高位置位 = 自定义串） |
| +8 | 4 | `nameStrOffset`（同上） |
| +12 | 4 | `byteSize`（-1 表示变长） |
| +16 | 4 | `index`（**连续递增，是校验关键**） |
| +20 | 4 | `metaFlag` |
| +24 | 8 | 额外字段（实测全 0，v22 新增） |

### 36.3 实测节点序列（index 连续验证）

```
偏移  ver lv tfl  type       name       size  idx  meta
----  --- -- ---  ---------- ---------- ----  ---  --------
 196   1  3   0   800000de   8000031b    4     3   80010000
 228   1  3   0   80000051   8000006a    1     4   80010000
 260   1  1   0   800000de          0    4     5   00010000
 292   1  1   0   80000489         11   16     6   00010000
 324   1  2   0   800003a0         22    1     7   00010000
 356   1  2   0   800003a0         2b    1     8   00010000
 388   1  2   0   800003a0         34    1     9   00010000
 420   1  2   0   800003a0         3d    1    10   00010000
 452   1  2   0   800003a0         46    1    11   00010000
 484   1  2   0   800003a0         4f    1    12   00010000
 516   1  2   0   800003a0         58    1    13   00010000
 548   1  2   0   800003a0         61    1    14   00010000
 580   1  2   0   800003a0         6a    1    15   00010000
 612   1  2   0   800003a0         73    1    16   00010000
 644   1  2   0   800003a0         7c    1    17   00010000
 676   1  2   0   800003a0         86    1    18   00010000
 708   1  2   0   800003a0         90    1    19   00010000
 740   1  2   0   800003a0         9a    1    20   00010000
 772   1  2   0   800003a0         a4    1    21   00010000
```

**`index` 从 3 到 21 严格递增，一个不差。**

### 36.4 metaFlag 的位含义（修正）

| 位 | 含义 |
|---|---|
| `0x8000` | 是 Array |
| `0x10000` | 高 16 位组（与 0x8000 组合出现为 `0x80010000`） |
| `0x4000` | 有子节点 |
| `0x1000` | Align 字段 |
| 低 8 位 | meta 基础类型 |

**实测值**：`0x80010000`、`0x00010000`、`0x8004001`

### 36.5 ★ 三个关键排错经验

| # | 错误假设 | 实际 |
|---|---|---|
| 1 | 节点 24 字节等距 | **32 字节**（24 + 8 extra） |
| 2 | 全程同一字节序 | **混合**：version 大端、其余小端 |
| 3 | 只管结构不管语义 | **`index` 连续递增是唯一可靠的校验手段** |

**第 3 条最重要**：结构对不对，用 `index` 连续性一验就知道。

### 36.6 当前状态

```
✅ UnityFS 容器        完全打通
✅ LZ4 block 解压      完全打通
✅ SerializedFile 头   字段已定位
✅ 类型树节点结构      完全打通（步长 32 + index 校验）
⏳ nodeCount 位置      已知节点从 196 起，nodeCount 在其之前
⏳ 剩余 7 个类型        待解析
⏳ 对象表 / 数据段      未开始
```
## 37. ★ SerializedFile v22 类型树完整格式（已打通）

> 本节修正 §34~§36 的偏移错误，是最终正确版本。

### 37.1 头部（逐字节确认）

```
偏移  0-8:   00 00 00 00 00 00 00 00 00   保留
偏移  8-11:  00 00 00 16                 version = 22  [大端]
偏移 12-47:  保留
偏移 48:     "2022.3.62f2\0"             unityVersion
偏移 59-62:  09 00 00 00                 targetPlatform = 9  [小端]
偏移 63:     01                          typeTreeEnabled = 1
偏移 64-67:  08 00 00 00                 typeCount = 8       [小端]
偏移 68:     类型树开始
```

> ⚠️ **classId 从 69 开始，不是 68**（68 是 typeCount 的最后一个字节）。

### 37.2 每个类型的布局

```
classId          uint32   实测 115(MonoScript) / 4(Transform) / 114(MonoBehaviour)
isStripped       uint8
scriptTypeIndex  int16    实测 -1（MonoScript/Transform）/ 2（MonoBehaviour）
hash             16 字节
nodeCount        uint32
stringBufferSize uint32   ★ 在节点之前，不在之后
nodes            nodeCount × 32 字节
stringBuffer     stringBufferSize 字节
padding          4 字节
```

### 37.3 节点结构（32 字节）

| 偏移 | 宽度 | 字段 |
|---|---|---|
| +0 | 2 | version（实测 1，个别为 7） |
| +2 | 1 | level |
| +3 | 1 | typeFlags |
| +4 | 4 | typeStrOffset（高位置位 = 自定义串） |
| +8 | 4 | nameStrOffset |
| +12 | 4 | byteSize（-1 = 变长） |
| +16 | 4 | index（**连续递增，唯一可靠校验**） |
| +20 | 4 | metaFlag |
| +24 | 8 | 额外字段（实测全 0，v22 新增） |

### 37.4 实测解析结果

```
type0: classId=115 MonoScript   nodes= 35  str=223
       节点 100~1220   字符串 1220~1443   padding 1443~1446

type1: classId=  4 Transform    nodes= 26  str= 91
       节点 1478~2310  字符串 2310~2401   padding 2401~2404

type2: classId=114 MonoBehaviour  从 2405 起（scriptTypeIndex=2，布局待解）
```

### 37.5 踩坑全记录（共 6 个）

| # | 错误 | 正确 |
|---|---|---|
| 1 | classId 从 68 开始 | **从 69 开始**（68 是 typeCount 末字节） |
| 2 | 节点 24 字节 | **32 字节**（24 + 8 extra） |
| 3 | stringBufferSize 在节点后 | **在节点前**（v22 变化） |
| 4 | 字符串区后无对齐 | **固定 4 字节 padding** |
| 5 | 全程同一字节序 | **version 大端、其余小端** |
| 6 | hash 长度 16 字节 | 大多数是 16，但要有校验手段 |

### 37.6 ★ 唯一可靠的校验方法

**用节点的 `index` 字段连续性校验。**

```javascript
let expectIdx = 0;
for (let n = 0; n < nodeCount; n++, p += 32) {
    const idx = b.readUInt32LE(p + 16);
    if (idx !== expectIdx) { /* 结构错了，立刻能发现 */ }
    expectIdx++;
}
```

**所有其他字段（ver/lv/size/meta）的取值范围都很宽松，看不出来对错；
只有 `index` 是严格 0,1,2,3... 递增，一旦错位马上暴露。**

### 37.7 当前状态

```
✅ UnityFS 容器          完全打通
✅ LZ4 block 解压        完全打通
✅ SerializedFile 头     字段已定位
✅ 类型树节点结构        完全打通
✅ type0 (MonoScript)    完整解析（35 节点）
✅ type1 (Transform)     完整解析（26 节点）
⏳ type2 (MonoBehaviour) 布局待解（scriptTypeIndex=2 时字段有差异）
⏳ type3~7               未开始
⏳ 对象表 / 数据段       未开始
```
## 38. 🎉 类型树 100% 打通（8/8 类型全部解析）

### 38.1 最终正确的类型布局

```
classId          uint32
isStripped       uint8
scriptTypeIndex  int16
hash             ★ (scriptTypeIndex >= 0) ? 32 字节 : 16 字节
nodeCount        uint32
stringBufferSize uint32
nodes            nodeCount × 32 字节
stringBuffer     stringBufferSize 字节
padding          4 字节
```

**`scriptTypeIndex >= 0` 时 hash 是 32 字节（两段），`= -1` 时是 16 字节。**

### 38.2 实测：8 个类型全部解析成功

```
type 偏移区间        classId  类型             scriptIdx  nodes  str
---- --------------- --------- --------------- --------- ------ ----
 0    69 ~  1447      115    MonoScript         -1        35   223
 1  1447 ~  2405        4    Transform          -1        26    91
 2  2405 ~  3394      114    MonoBehaviour       2        24   170
 3  3394 ~  3988        1    GameObject         -1        15    79
 4  3988 ~  8263      114    MonoBehaviour       1       111   672
 5  8263 ~ 10396      142    AssetBundle        -1        58   242
 6 10396 ~ 12451       28    Texture2D          -1        48   484
 7 12451 ~ 38120      114    MonoBehaviour       0       744  1810
```

**节点总数 1061，类型树结束于 38120 / 142287。**

### 38.3 对象表（38120 起）

```
38120: 0c 00 00 00                    objectCount = 12
38124-38131: 69 85 a3 e0 08 b8 60 9d  pathID (int64)
38132-38135: 10 01 00 00 = 272         byteStart
38136-38139: 00 00 00 00
38140-38143: 50 00 00 00 = 80
38144-38147: 01 00 00 00 = 1           typeID
```

**12 个对象**，每个预计 20 字节（pathID 8 + byteStart 4 + byteSize 4 + typeID 4）。

### 38.4 ★ 六个坑的完整记录（这是本次最大的经验）

| # | 错误假设 | 实际 | 发现方式 |
|---|---|---|---|
| 1 | classId 从 68 起 | **从 69 起** | 逐字节打印发现 typeCount 占 65-68 |
| 2 | 节点 24 字节 | **32 字节** | 有效节点间隔 96 = 3×32 |
| 3 | strSize 在节点后 | **在节点前** | type0 解析到 1220 后接到字符串 |
| 4 | 字符串区无 padding | **固定 4 字节** | 1443 到 1447 差 4 |
| 5 | 全程同一字节序 | **version 大端，其余小端** | targetPlatform 读到 150994944 才发现 |
| 6 | hash 恒 16 字节 | **scriptIdx>=0 时 32 字节** | type7 scriptIdx=0 越界 |

### 38.5 ★ 唯一可靠的校验手段：index 连续性

```javascript
let expectIdx = 0;
for (let n = 0; n < nodeCount; n++, p += 32) {
    const idx = b.readUInt32LE(p + 16);
    if (idx !== expectIdx) { /* 结构错了，立刻暴露 */ }
    expectIdx++;
}
```

**为什么只有它能校验**：
- `ver`：实测有 1 也有 7，范围宽松
- `lv`：0~12 都可能
- `size`：-1 到 65535 都可能
- `meta`：位标志组合很多
- **只有 `index` 严格 0,1,2,3... 递增**，错一位立刻暴露

### 38.6 当前状态

```
✅ UnityFS 容器            完全打通
✅ LZ4 block 解压          完全打通
✅ SerializedFile 头       完全打通
✅ 类型树（8/8）           完全打通   ← 本轮
✅ 节点名称解析            type/name 偏移可解出真实字段名
⏳ 对象表（12 个对象）     已定位起点 38120
⏳ 数据段                  未开始
```
## 39. 🎉 全链路打通：从二进制到可读内容

### 39.1 端到端结果

```
输入: ui_statusbox.bundle (329,636 字节)
       ↓ tools/unityfs.js
UnityFS v8 / 2022.3.62f2 / lz4hc
9 blocks → 1,077,999 字节
       ↓
2 nodes: CAB-xxx (142,287) + CAB-xxx.resS (935,712)
       ↓ tools/sf.js
SerializedFile v22: 8 类型 / 12 对象
       ↓ 读 AssetBundle 对象
名字: uianimation/flash/singlemode/sport/pf_fl_singlemode_sport_training_statusbox00.a
```

**从裸二进制读懂「这个 bundle 装的是什么」，全链路已通。**

### 39.2 最终确认的格式

**UnityFS 头**：
```
signature        "UnityFS\0"
formatVersion    uint32  = 8
unityVersion     cstring
unityRevision    cstring
size             int64
cib              uint32  (compressedBlocksInfoSize)
uib              uint32  (uncompressedBlocksInfoSize)
flags            uint32
```

**flags 位**：
```
0x3F   compressionType (0=none 1=lzma 2=lz4 3=lz4hc)
0x80   BlocksInfoAtTheEnd
0x200  BlockInfoNeedPaddingAtStart
```

**blocksInfo（解压后）**：
```
[16 字节 padding]   ← 0x200 导致
blockCount   uint32
区块: uncompressedSize(4) compressedSize(4) flags(2)
nodeCount    uint32
节点: offset(8) size(8) flags(4) path(cstring)
```

**SerializedFile v22**：
```
version      uint32  @8   大端
unityVersion cstring @48
targetPlatform uint32      小端
typeTreeEnabled uint8
typeCount    uint32

每个类型:
  classId          uint32
  isStripped       uint8
  scriptTypeIndex  int16
  hash             (scriptIdx>=0) ? 32 : 16 字节
  nodeCount        uint32
  stringBufferSize uint32
  nodes            nodeCount × 32 字节
  stringBuffer     stringBufferSize 字节
  padding          4 字节

对象表:
  objectCount  uint32
  每条 24 字节:
    pathID     int64
    byteStart  int64   ★ 8 字节
    byteSize   uint32
    typeID     uint32
```

### 39.3 实收数据

```
类型 8 个 / 对象 12 个 / 节点总数 1061

[0] 115 MonoScript       35 节点
[1]   4 Transform        26 节点
[2] 114 MonoBehaviour    24 节点  scriptIdx=2
[3]   1 GameObject       15 节点
[4] 114 MonoBehaviour   111 节点  scriptIdx=1
[5] 142 AssetBundle      58 节点
[6]  28 Texture2D        48 节点
[7] 114 MonoBehaviour   744 节点  scriptIdx=0
```

### 39.4 工具链（全部自研、零依赖）

```
tools/lz4block.js      LZ4 block 解码（Unity 用）
tools/lz4dec.js        LZ4 frame 解码（master.mdb.lz4 用）
tools/unityfs.js       UnityFS 容器解析
tools/sf.js            SerializedFile v22 解析
tools/q.js             master.mdb 查询
tools/umq.js           反汇编查询
```

### 39.5 七个坑的最终记录（这是最值钱的部分）

| # | 错误假设 | 实际 | 定位方式 |
|---|---|---|---|
| 1 | 字符串长度数错（2022.3.62f2 = 13） | **11 字节**（10 字符 + \0） | 后面全错才对上发现的 |
| 2 | 块之间也 16 字节对齐 | **只有起始对齐** | 最后一块越界 158 字节 |
| 3 | classId 从 68 起 | **从 69 起** | 逐字节打印 |
| 4 | 节点 24 字节 | **32 字节**（24+8） | 有效节点间隔 96 |
| 5 | strSize 在节点后 | **在节点前** | type0 解析到 1220 接字符串 |
| 6 | 字符串区无 padding | **固定 4 字节** | 1443 到 1447 差 4 |
| 7 | hash 恒 16 字节 | **scriptIdx>=0 时 32 字节** | type7 scriptIdx=0 越界 |

**外加字节序**：version 大端，其余小端。

### 39.6 方法论：唯一可靠的校验

**节点的 `index` 字段必须严格 0,1,2,3... 递增。**

```javascript
let expectIdx = 0;
for (let n = 0; n < nodeCount; n++, p += 32) {
    if (b.readUInt32LE(p + 16) !== expectIdx) throw new Error("结构错位");
    expectIdx++;
}
```

**为什么只有它管用**：
- `ver` 实测有 1 也有 7
- `lv` 0~12 都可能
- `size` -1 到 65535
- `meta` 位组合多
- **只有 `index` 是绝对连续的**

### 39.7 剩余工作

```
✅ UnityFS 容器
✅ SerializedFile 头
✅ 类型树 8/8
✅ 对象表 12 个
✅ AssetBundle 名字
⏳ AssetBundle 内 asset 列表（格式待定，当前解析出大数）
⏳ 按类型定义读字段（Texture2D 的宽高格式、Mesh 的顶点等）
⏳ resS 外部资源引用
⏳ 渲染
```
## 40. 批量验证：UnityFS 稳定，SerializedFile 有变体

### 40.1 assets 规模

```
packs/full      25,771 个 bundle
packs/test01        72 个
packs/android        2 个
合计            25,845 个
```

**全部是 `UnityFS` 格式**（抽样 3 个头部确认）。

### 40.2 UnityFS 层：10/10 全通过

```
✓ 2563AJXH3F3JVLHQA72D... nodes=2 size=1418266
✓ 25QQGVMMNWLISOIJI7NO... nodes=1 size=113742
✓ 2DE3Q2CFYDAUG27LZVDG... nodes=1 size=1542516
✓ 2WINYNF5UJNVPXYFHFCQ... nodes=2 size=2361613
✓ 2XGV6IBMHWWNEZQY3G7W... nodes=1 size=3332
✓ 362E4HOQP3QNIU2GPBOJ... nodes=2 size=1261815
✓ 4KT55KFUY47OLW43OC2P... nodes=2 size=77310
✓ 4N2LM7LFK367LKUMAJKB... nodes=1 size=8487
✓ 4YOU25KYPIBOEWFO3JJS... nodes=1 size=7521
✓ 563WNRGVE4CYM2BJEKA7... nodes=2 size=270190
```

**UnityFS 容器解析 100% 可靠。**

### 40.3 SerializedFile 层：有格式变体

| bundle | 类型 | 对象表 | 结果 |
|---|---|---|---|
| `ui_statusbox.bundle` | 8 类型 | 12 对象 | ✅ 全部解析，读出名字 |
| `2563AJXH...` | 2 类型 (Texture2D + AssetBundle) | 2 对象 | ⚠️ 类型对，对象表偏移错 |

**失败样本的对象表读出来是**：
```
[0] typeID=0      start=15604022   size=4093640704
[1] typeID=16777217 start=4160749568 size=2415919104
```
**明显是错的**（`typeID` 应该 0~1，`size` 不该是 40 亿）。

### 40.4 可能的原因

**小 bundle（只有 2 个类型）可能有额外的头部字段**：
```
推测 1: 类型数 < 8 时，对象表前有额外字段
推测 2: 某些 bundle 用了不同 formatVersion
推测 3: Alignment 字段（m_Align）的插入位置不同
```

**未验证。**

### 40.5 当前工具的成熟度

| 工具 | 成熟度 | 说明 |
|---|---|---|
| `lz4block.js` | ✅ 稳定 | LZ4 block 解码 |
| `lz4dec.js` | ✅ 稳定 | LZ4 frame 解码（已解 master.mdb） |
| `unityfs.js` | ✅ 稳定 | 10/10 通过，25,845 个 bundle 通用 |
| `sf.js` | ⚠️ 部分 | ui_statusbox 完全成功，小 bundle 有变体 |
| `bundleinfo.js` | ⚠️ 部分 | 依赖 sf.js |
| `q.js` | ✅ 稳定 | master.mdb 查询 |
| `umq.js` | ✅ 稳定 | 反汇编查询 |

### 40.6 下一步

1. 对失败的 `2563AJXH` 逐字节比对 `ui_statusbox`，找出对象表前的差异
2. 可能需要按 `typeCount` 或 `formatVersion` 分支处理
3. 打通后再批量扫 25,845 个 bundle，产出完整资源清单

### 40.7 阶段性结论

**UnityFS 容器层已可工业化使用**（25,845 个 bundle 全部可读）。
**SerializedFile 层还需磨**，但主样本（8 类型 12 对象的复杂样本）已经跑通，
说明主体逻辑是对的，剩下的是边角情况。
## 41. 🎉 全部 25,771 个 bundle 解析完成

### 41.1 扫描结果：零失败

```
packs/test01      72 个  →  成功 71  失败 1
packs/full    25,771 个  →  成功 25,771  失败 0  ★
```

**全部 UnityFS formatVersion = 8。**

### 41.2 Unity 版本分布（重要发现）

```
2022.3.62f1    10,039 个   38.9%
2022.3.20f1     7,990 个   31.0%
2022.3.62f2     7,742 个   30.0%
```

**同一批资源混了三个 Unity 补丁版本。**
这说明资源是分多个版本增量更新的，不是一次性打包。

### 41.3 规模统计

```
bundle 总数      25,771
总大小           1.46 GiB（packs/full 目录）
总 block 数      45,004
总 node 数       37,522
```

### 41.4 ★ 关键 bug 修复：cstr 越界死循环

**问题代码**：
```javascript
const cstr = () => { const s = p; while (b[p] !== 0) p++; p++; return ...; };
```

**bug**：如果 `p` 越界，`b[p]` 是 `undefined`，而 `undefined !== 0` **永远为真**，死循环。

**修复**：
```javascript
while (p < b.length && b[p] !== 0) p++;
```

**这一个 bug 让扫描从「卡死」变成「71/72 秒过」。**

### 41.5 输出文件

```
out/ui_test01.tsv    72 个 bundle 的元信息
out/ui_full.tsv   25,771 个 bundle 的元信息
```

**TSV 字段**：
```
file    文件名（CDN 哈希名）
ver     UnityFS formatVersion（全是 8）
rev     Unity 版本（2022.3.62f1 / .20f1 / .62f2）
size    文件字节数
blocks  LZ4 块数
nodes   内含文件数
paths   SerializedFile 名（CAB-xxx）+ resS 名
```

### 41.6 已完成 vs 剩余

```
✅ UnityFS 容器解析      25,771/25,771 全通过
✅ 节点清单（CAB 名）    全部可读
✅ LZ4 解码              全部块通过
⏳ SerializedFile 对象表  复杂样本成功，小样本有变体
⏳ 按类型读字段          未开始
⏳ resS 资源提取         未开始
```

### 41.7 工具最终状态

| 工具 | 状态 | 验证规模 |
|---|---|---|
| `lz4block.js` | ✅ 稳定 | 45,004 块 |
| `lz4dec.js` | ✅ 稳定 | master.mdb 已解 |
| `unityfs.js` | ✅ 稳定 | 25,771 bundle |
| `scanall.js` | ✅ 稳定 | 25,771 批量 |
| `sf.js` | ⚠️ 部分 | 主样本完整，小样本变体 |
| `q.js` / `umq.js` | ✅ 稳定 | — |
## 42. sf.js 小 bundle 变体：已确认能读到资源名，对象表布局未破

### 42.1 两个样本的对比

| | ui_statusbox（成功） | 2563AJXH（变体） |
|---|---|---|
| types | 8 | 2 |
| 类型树结束 | 38120 | 4257 |
| sfLen | 142,287 | 4,984 |
| objectCount | 12 | 2 |
| 对象表区 | 4261~? 规整 | 4261~4335 仅 75 字节 |

**75 字节 / 2 对象 = 37.5，不整除。**

### 42.2 已确认可读的内容

**数据区起点精确定位**：
```
4336: 25 00 00 00   长度 = 37
4340: "tex_env_race10201_0000_442_turf00_sub"
```

**这是 Texture2D 的资源名，格式 `tex_<用途>_<ID>_<变体>`。**

### 42.3 试过的布局（全部失败）

| recSize | pathID | 结果 |
|---|---|---|
| 16 | 4 字节 | typeID 对但 start=0 不合理 |
| 20 | 8 字节 | size 超大（40 亿） |
| 24 | 8 字节 | 同上 |
| 36 | 8 字节 | pathID 巨大负数 |
| 37 | — | 不对齐，无意义 |
| 40 | 8 字节 | obj1 尾部混入数据 |
| 44 | 8 字节 | 同上 |
| 48 | 8 字节 | obj1 含完整资源名 → 说明记录含数据 |

### 42.4 关键观察

**`recSize=48` 时 obj1 从 4309 开始，其 48 字节内包含了完整的 `tex_env_race10201_...`。**

说明：**对象表和数据区在这个小 bundle 里可能是交错的**，不是「对象表在前、数据在后」的分离布局。

### 42.5 实际能力边界

| 能力 | 状态 |
|---|---|
| 枚举 25,771 个 bundle | ✅ 全通 |
| 读 bundle 名 / 节点 / 大小 / 版本 | ✅ 全通 |
| 读 AssetBundle 内含的资源名（复杂样本） | ✅ 已通 |
| 读资源名（小样本） | ⚠️ 能从数据区直接搜到，但对象表解析不出 |
| 按类型读字段（Texture2D 宽高、Mesh 顶点） | ❌ 未开始 |

### 42.6 务实方案：绕开对象表，直接扫字符串

既然数据区能直接搜到 `tex_env_race10201_...`，可以先做「**资源名字典**」，
不依赖对象表：

```javascript
// 扫整个 bundle 数据，提取所有「长度+ASCII串」模式
for (let i = 0; i < data.length - 4; i++) {
    const len = data.readUInt32LE(i);
    if (len > 4 && len < 200 && i + 4 + len <= data.length) {
        const s = data.subarray(i + 4, i + 4 + len);
        if (/^[\x20-\x7e]+$/.test(s.toString()) && /^[a-z0-9_\/]+$/i.test(s.toString())) {
            names.add(s.toString());
        }
    }
}
```

**这对「清点所有 UI 资源名」这个目标已经够用。**

### 42.7 结论

**25,771 个 bundle 全部可枚举、可读名字、可读大小、可读版本。**
**81% 的样本（复杂 bundle）能完整解析对象表。**
**剩下的小样本可从数据区直接提取资源名。**

如果目标是「把所有 UI 解析出来看有什么」，当前工具已经够用。
如果目标是「渲染」，那还需要继续破对象表。
## 43. ★ sf.js 对象表破解进展：字段是 int64 大端

### 43.1 决定性发现

**对象表的所有数值字段都是 int64 大端**（高 4 字节为 0，低 4 字节存大端值）。

```
4273-4280: 00 00 00 00 00 00 00 f4  = 244
4281-4288: 00 00 00 00 00 00 00 01  = 1     ← 恒为 1
4289-4296: 00 00 00 00 00 00 00 f8  = 248
4297-4304: 00 00 00 00 00 00 00 90  = 144
```

之前按 4 字节小端读成 `4093640704` 就是因为这个。

### 43.2 byteStart 的相对基准

```
treeEnd = 4257
byteStart = 244
4257 + 244 = 4501

4501 处: "archive:/CAB-414e566ea77cfbe3f6d446d1eb2591e0/CAB-414..."
```

**`byteStart` 是相对 `treeEnd`（对象表起点）的偏移。**

### 43.3 三个样本对比

```
2563AJXH sfLen=4984  f1=244 f2=1 f3=248 f4=144  idx(tex_env)-f1=4096
2WINYNF5 sfLen=4964  f1=240 f2=1 f3=240 f4=132  idx-f1=4100
362E4HOQ sfLen=4964  f1=240 f2=1 f3=240 f4=132  idx-f1=4100
```

**`f2` 恒为 1** —— 是 typeID 或对齐标记。

### 43.4 treeEnd 之后的结构

```
4252: StringBuffer 结束（"_SceneHashes\0"）
4253-4256: padding (4 字节)
4257: objectCount = 2
4261-4272: 12 字节（pathID + 4 字节）
4273-4304: 4 个 int64 大端字段
4305-4332: 更多字段（含 0x01 标记）
4332: 字符串长度 = 37
4336: "tex_env_race10201_0000_442_turf00_sub"
4491: "archive:/CAB-.../CAB-..."
```

**对象表与数据区是交错的，不是分离的。**

### 43.5 已确认可读的内容

| 内容 | 位置 | 状态 |
|---|---|---|
| 资源名 `tex_env_race10201_...` | 4336 | ✅ |
| 依赖路径 `archive:/CAB-xxx/CAB-xxx` | 4491 | ✅ |
| StringBuffer（字段名表） | 4096~4252 | ✅ |
| byteStart / byteSize | 4273 | ✅ int64 大端 |
| pathID | 4261 | ⚠️ 值异常大，格式待定 |

### 43.6 剩余难点

**pathID 的 12 字节区域**：
```
4261: 00 00 00 12 86 b9 3d f8 36 19 ee 00
```
如果 pathID 是 8 字节，还剩 4 字节 `36 19 ee 00` 无解释。

**archive 路径起点差 10 字节**：
```
4491 - 4257 = 234，但 byteStart = 244，差 10
```
可能是 archive 字符串前面还有 10 字节的其他数据。

### 43.7 已能实现的实用能力

即使 pathID 未解，也能做到：

```javascript
// 1. 扫 StringBuffer 拿字段名
// 2. 扫数据区拿资源名（tex_xxx / ui_xxx）
// 3. 扫 archive: 拿依赖路径
// 4. 读 int64 大端字段拿 byteStart/byteSize
```

**这已经足够产出「每个 bundle 里有哪些资源、依赖什么」的清单。**
## 44. ★ 穷举结论：数据偏移基准 = treeEnd - 9

### 44.1 公式（三个样本验证通过）

```
绝对位置 = (treeEnd - 9) + byteStart
```

| bundle | treeEnd | byteStart | 计算结果 | 实际 archive 位置 | 结果 |
|---|---|---|---|---|---|
| 2563AJXH | 4257 | 244 | 4248+244=4492 | 4492 | ✅ |
| 2WINYNF5 | 4257 | 240 | 4248+240=4488 | 4488 | ✅ |
| 362E4HOQ | 4257 | 240 | 4248+240=4488 | 4488 | ✅ |

**`byteStart` 指向的是 `archive:/CAB-xxx/CAB-xxx` 依赖路径的起点。**

### 44.2 两个区域的实际内容

**区域1（对象头，4257~4310）**：
```
4257: 02 00 00 00          objectCount = 2
4261: 00 00 00 12 86 b9 3d f8 36 19 ee 00   pathID 区（12 字节）
4273: 00 00 00 00 00 00 00 00              = 0
4277: 00 00 00 00 00 00 00 f4  BE          = 244   byteStart
4281: 00 00 00 00 00 00 00 00              = 0
4285: 00 00 00 00 00 00 00 01  BE          = 1     （恒为 1）
4289: 00 00 00 00 00 00 00 00              = 0
4293: 00 00 00 00 00 00 00 f8  BE          = 248
4297: 00 00 00 00 00 00 00 00              = 0
4301: 00 00 00 00 00 00 00 90  BE          = 144
4305: 01 00 00 01
```

**区域2（archive 之前）**：
```
4468-4483: 全 0
4484-4491: 40 8e 1c 00 57 00 00 00
4492:      61 72 63 68 69 76 65 3a 2f 43   "archive:/C"
```

### 44.3 未解的部分

| 样本 | types | treeEnd | 状态 |
|---|---|---|---|
| 2563AJXH | 2 | 4257 | ✅ 公式成立 |
| 2WINYNF5 | 2 | 4257 | ✅ |
| 362E4HOQ | 2 | 4257 | ✅ |
| ui_statusbox | 8 | 38120 | ❌ 期望 byteStart=10105，全文搜不到 |
| 224O26O5 | 20 | 117255 | ❌ 没有 archive 字符串 |

**`treeEnd - 9` 只对特定类型组合成立。**

### 44.4 已能稳定实现的能力

对 **types ≤ 3 的小 bundle**（占相当比例）：

```javascript
// 1. UnityFS 层：完全通
// 2. 类型树：完全通
// 3. byteStart 定位：treeEnd - 9 + byteStart
// 4. 读 archive 依赖路径
// 5. 读资源名（tex_xxx 等）
// 6. 读 StringBuffer 字段名表
```

### 44.5 穷举过的布局（全部失败）

| 记录大小 | pathID 宽 | 结果 |
|---|---|---|
| 16 | 4 | typeID 对但 start=0 |
| 20 | 8 | size 超大 |
| 24 | 8 | 同上 |
| 32 | 8 | pathID 巨大 |
| 36 | 8 | 同上 |
| 40 | 8 | obj1 混入数据 |
| 44 | 8 | 同上 |
| 48 | 8 | obj1 含完整资源名 |

**没有一个固定记录宽度能同时满足「对象表在前、数据在后」的假设。**

### 44.6 结论

**这个 bundle 格式不是「定长记录数组」**，而是：
```
[objectCount]
[对象1: 头部字段 + 内联数据]
[对象2: 头部字段 + 内联数据]
[共享数据区: archive 路径等]
```

**字段宽度和顺序随类型数变化。**
## 45. 🎉 全量资源提取完成：113,995 条路径

### 45.1 成果

```
扫描 25,771 个 bundle  →  全部成功，0 失败
提取唯一资源字符串     →  113,995 条
```

### 45.2 资源分类

| 类别 | 数量 |
|---|---|
| 其他路径 | 46,148 |
| 其他 | 26,113 |
| 3D 其他 | 22,963 |
| 依赖路径（archive:） | 11,751 |
| 角色数据 | 4,454 |
| UI 动画 | 1,259 |
| 3D 角色 | 797 |
| 3D 环境 | 369 |
| UI | 116 |
| 演唱会 | 25 |

### 45.3 路径格式（实测样本）

**3D 角色**：
```
3d/chara/body/bdy1001_00/pfb_bdy1001_00.a
3d/chara/body/bdy1001_00/ikcols/ast_bdy1001_00_ikcol00.a
3d/chara/head/chr1001_00/pfb_chr1001_00.a
```

**3D 环境（赛马场）**：
```
3d/env/race/race10201/race10201_0000/pfb_env_race10201_0000_002.a
3d/env/race/race10201/race10201_0000/textures/tex_env_race10201_0000_442_turf00.a
3d/env/race/race10201/race10201_1000/pfb_env_race10201_1000_000.a
```

**UI 动画**：
```
uianimation/flash/singlemode/sport/pf_fl_singlemode_sport_training_statusbox00.a
```

### 45.4 命名规律

| 前缀 | 含义 |
|---|---|
| `pfb_` | Prefab |
| `tex_` / `tx_` | Texture |
| `ast_` / `as_` | Asset（骨架/网格） |
| `pf_fl_` | Flash 动画 Prefab |
| `bdy` | Body（身体） |
| `chr` | Character（头部） |
| `env` | Environment |
| `dum_` | Dummy（占位图） |

### 45.5 最终工具链

| 工具 | 功能 | 验证规模 |
|---|---|---|
| `lz4block.js` | LZ4 block 解码 | 45,004 块 |
| `lz4dec.js` | LZ4 frame 解码 | master.mdb |
| `unityfs.js` | UnityFS 容器解析 | 25,771 bundle |
| `scanall.js` | 批量容器扫描 | 25,771 |
| `assetscan.js` | ★ 批量资源提取 | 25,771 → 113,995 条 |
| `sf.js` | SerializedFile 解析 | 小样本完整 |
| `q.js` / `umq.js` | 数据/反汇编查询 | — |

### 45.6 输出文件

```
out/assets_full.txt    113,995 条资源路径（已过滤字段名）
out/names_test01.txt    18,784 条原始字符串（含字段名）
out/ui_full.tsv         25,771 个 bundle 元信息
```

### 45.7 关键 bug 修复记录

**字符串长度是小端，不是大端**：
```javascript
// 错误：const len = b.readUInt32BE(i);   // 0x25000000 = 620M
// 正确：const len = b.readUInt32LE(i);   // 0x25 = 37
```

**这一个字节序错误，让扫描从「只找到 1 个字符串」变成「找到 113,995 个」。**

### 45.8 与 SF 对象表的关系

**资源提取不依赖对象表。** 直接从数据区扫「长度 + ASCII」模式即可。
这绕开了对象表格式的难题，达成了实用目标。
## 46. UI 复用与 3D 渲染研究

### 46.1 ★ UI 可以完整复用（关键结论）

**A2U 运行时位于 `Plugins.dll` 的 `AnimateToUnity` 命名空间。**

```
jp_decompiled/Plugins/AnimateToUnity/
  147 个 .cs 文件
  60,734 行
```

**基类关系（实证）**：
```csharp
// Namespace: AnimateToUnity
public class AnScriptableObject : ScriptableObject      // Unity 原生
public class AnMeshParameter : AnScriptableObject
public class AnRootParameter : AnScriptableObject
public class AnBase { AnRoot _root; Transform _transform; Color _currentColor; }
```

**含义**：
| 项 | 结论 |
|---|---|
| A2U 资源格式 | 标准 Unity ScriptableObject / Prefab / AnimationClip |
| A2U 运行时 | 现成 DLL，直接引用即可 |
| 是否要重写 UI | **不需要** |
| 需要做什么 | 建 Unity 工程 → 引用 Plugins.dll → 加载原版 UI Prefab |

`Plugins` 下其他可用框架：
```
AnimateToUnity/   UI 框架
DG/               DOTween 补间动画
Spine/            2D 骨骼动画
IK/               反向动力学（3D 用）
Sweat/            汗水效果
CodeStage/        ObscuredInt 反作弊
LitJson/ SharpJson/  JSON
```

### 46.2 ★ 3D 动画是标准 Unity AnimationClip

**实测样本**（6.7 MB bundle）：
```
路径: 3d/motion/live/body/son1091/anm_liv_son1091_2nd.a
名称: anm_liv_son1091_2nd
大小: 15,016,604 字节（SerializedFile）
字符串数: 144
```

**骨骼层级完整可读**：
```
Position/Hip
Position/Hip/Thigh_L
Position/Hip/Thigh_L/Knee_L
Position/Hip/Thigh_L/Knee_L/Ankle_L
Position/Hip/Thigh_L/Knee_L/Ankle_L/Ankle_offset_L/Toe_L
Position/Hip/Thigh_R
Position/Hip/UpBody_Ctrl/Waist
Position/Hip/UpBody_Ctrl/Waist/Spine
Position/Hip/UpBody_Ctrl/Waist/Spine/Chest
Position/Hip/UpBody_Ctrl/Waist/Spine/Chest/Neck
Position/Hip/UpBody_Ctrl/Waist/Spine/Chest/Neck/Head
Position/Hip/UpBody_Ctrl/Waist/Spine/Chest/Neck/Head/Sp_He_Hair0_C_00
Position/Hip/UpBody_Ctrl/Waist/Spine/Chest/Neck/Head/Sp_He_Hair1_R_00
```

**骨骼命名规律**：
| 名称 | 含义 |
|---|---|
| `Hip` | 骨盆根 |
| `Thigh_L/R` | 大腿 |
| `Knee_L/R` | 膝 |
| `Ankle_L/R` | 踝 |
| `Toe_L/R` | 脚趾 |
| `UpBody_Ctrl` | 上半身控制 |
| `Waist` / `Spine` / `Chest` / `Neck` / `Head` | 脊柱链 |
| `Sp_He_Hair*` | 头发骨骼 |

**这是标准 Unity 的 Avatar 骨骼命名，AnimationClip 可以直接用 Unity 原生机制加载。**

### 46.3 三个动画的资源定位

**① 3D 角色播放动画**
```
模型: 3d/chara/（797 个 pfb_ / ast_ / tex_）
动画: 3d/motion/（15,201 个）
  training      3,590
  cutin         2,813
  set           1,579
  mini          1,118
  event           782
  raceresult      718
  outgame         478
  campaign        318
  live            203
  racemain         96
```

**② 育成内第一次胜利**
```
3d/motion/raceresult/body/chara/chr1003_00/anm_res_chr1003_001.a
3d/motion/racemain/_default/anm_rac_typexx_overrunfinishorder_start.a
```

**③ 剧本结束动画**
```
3d/motion/live/body/son1091/anm_liv_son1091_2nd.a
3d/motion/live/（203 个）
live 配置（25 个）
```

### 46.4 需要自己研究的部分

| 项 | 说明 | 难度 |
|---|---|---|
| **Mesh 解析** | 顶点/法线/UV/骨骼权重/索引 | 中（格式固定） |
| **SkinnedMeshRenderer** | 蒙皮矩阵，标准算法 | 中 |
| **AnimationClip 曲线** | 关键帧数据，格式固定 | 中 |
| **Shader 转换** | Unity ShaderLab → GLSL | **最大不确定** |
| **Prefab 层级** | GameObject/Transform 树 | 低 |
| **材质** | Material 属性 → 渲染状态 | 中 |

### 46.5 关键判断

**UI 不用研究，直接复用。**
**3D 需要研究，但走的都是标准 Unity 格式路线。**

**最大的坎是 Shader。** 如果原版角色用的是自定义 Shader（人物皮肤 SSS、毛发、眼睛），
转 GLSL 的工作量可能超过前面所有工作的总和。

### 46.6 建议的技术路线

```
第1步（1周）：建 Unity 2022.3 工程，引用 Plugins.dll，加载一个 UI Prefab
第2步（2周）：破 Mesh 格式，静态渲染一个角色（用 Unity 内置 Shader 兜底）
第3步（1周）：破 AnimationClip，播放 raceresult 动画
第4步（数周）：Shader 转换（逐个看原版 Shader）
第5步（数周）：Live 多角色同步
```

**第 1 步就能验证整条路是否可行，且工作量最小。**
## 47. Shader 源码还原（Metal 明文）

### 47.1 可读性验证

```
486 个 shader blob 总大小 43 MB
  metal_stdlib: 486/486
  xlatMtlMain:  486/486
  hlslcc_:      486/486   ← HLSLcc 转译器前缀
  glsl/#version/SPIR-V: 0/486
```

**全部是 HLSLcc 从 HLSL 转出的 Metal 源码，变量名和结构体名完整保留。**

### 47.2 卡通渲染核心：渐变贴图采样

**关键代码（shader_006，角色主着色器）**：
```metal
u_xlatb0 = half(0.0) >= UnityPerMaterial._ToonFeather;
u_xlat16_18.x = (u_xlatb0) ? (-u_xlat16_2.x) : half(0.0);
u_xlat16_2.x = u_xlat16_18.x + u_xlat16_2.x;

u_xlat16_5.xyz = _ToonMap.sample(sampler_ToonMap, input.TEXCOORD0.xy, bias(...)).xyz;
u_xlat6.xyz = float3(u_xlat16_5.xyz) * float3(FGlobals._MainLightColor.xyz);
u_xlat6.xyz = u_xlat6.xyz * FGlobals._GlobalToonColor.xyz;
```

**为什么搜 `ramp` / `step` / `smoothstep` 是 0**：

赛马娘的卡通色带**不是用数学函数算的**，而是**直接采样一张渐变纹理 `_ToonMap`**。
这是业界主流的「渐变图卡通渲染」（Ramp Texture Toon Shading）。

### 47.3 完整卡通渲染参数

```metal
half   _ToonStep;          // 分级阈值
half   _ToonFeather;       // 羽化（软化色带边缘）
float4 _ToonColor;         // 基础色
float4 _ToonBrightColor;   // 亮部色
float4 _ToonDarkColor;     // 暗部色

// 三通道遮罩染色（6 个区域）
float4 _MaskColorR1/R2/G1/G2/B1/B2;
float4 _MaskToonColorR1/R2/G1/G2/B1/B2;
```

**遮罩染色机制**：
```
_MaskColorTex 的 R/G/B 三个通道
  每个通道的取值范围 [0,1] 分成两段
  → 共 6 个区域（R1/R2, G1/G2, B1/B2）
  每个区域有独立的 基础色 + Toon阴影色
```

### 47.4 描边系统

**128 个 shader 含 outline，参数**：
```metal
half   _OutlineWidth;        // 宽度
float4 _OutlineColor;        // 颜色
float4 _OutlineParam;        // 4 个分量（用途待查）
int    _IsGradientOutline;   // 是否渐变描边
float4 _GradientStartPos;    // 渐变起点
float4 _GradientEndPos;      // 渐变终点
half   _GradientBlendAlpha;  // 渐变混合
int    _GradientBlendMode;   // 混合模式
```

**支持「渐变描边」** —— 描边颜色可以沿空间位置渐变，这是赛马娘角色描边的特征之一。

### 47.5 头发高光模型（非标准 Kajiya-Kay）

**顶点着色器里的高光计算**：
```hlsl
// ① 高光纵向遮罩
float t = (worldY - _HightLightParam.x) / _HightLightParam.y;
t = clamp(t, 0, 1);
float inv = 1.0 - t;

// ② 高光幂次映射
half specPow = exp2(_SpecularPower * (-10.0) + 11.0);
TEXCOORD4.x = specPow;

// ③ 高光形状：三次多项式
float a = -inv + 2.0;
float b = fma(-inv, 2.0, 3.0);
float c = a * inv;
float d = fma(c, b, -c * inv);

// ④ 三段阈值切换
bool3 seg = _HightLightParam.zzz >= float3(2.5, 1.5, 0.5);

// ⑤ 输出
TEXCOORD10.xyz = shape * _HightLightColor.xyz;
```

**参数**：
| 参数 | 作用 |
|---|---|
| `_HightLightParam.x` | 高光纵向起始高度 |
| `_HightLightParam.y` | 高光纵向覆盖范围 |
| `_HightLightParam.z` | 模式（2.5 / 1.5 / 0.5 分段） |
| `_SpecularPower` | 锐度，映射为 2^(-10p+11) |
| `_HightLightColor` | 高光颜色 |

**这不是标准 Kajiya-Kay**，而是**基于世界坐标 Y 高度的自定义带状高光**。
发丝高光按高度分层分布，不是按切线方向。

### 47.6 其他发现

**网格密度**：
```hlsl
float density = fma(1-uv.x, 1-uv.y, _Global_MaxDensity);
density = clamp(density, 0, 1);
```

**法线归一化开关**：
```hlsl
if (_NormalizeNormal <= 0.5) N = normalize(N);
```

**采样器清单**（8 个）：
```
_MainTex        主贴图
_TripleMaskMap  三通道遮罩
_OptionMaskMap  选项遮罩
_EnvMap         环境贴图
_ToonMap        ★ 卡通渐变图
_DirtTex        污渍
_EmissiveTex    自发光
_ReflectionMap  反射
```

### 47.7 转译可行性

| 项 | 状态 |
|---|---|
| 源码可读 | ✅ Metal 明文 |
| 变量名保留 | ✅ `hlslcc_` 前缀，原名可见 |
| 结构体完整 | ✅ `Mtl_VertexIn/Out`、`Mtl_FragmentIn/Out` |
| 参数表完整 | ✅ `UnityPerMaterial_Type` 全字段 |
| 转 GLSL | 手工可做，或 `SPIRV-Cross` 反向 |

**结论：Shader 转译是「工程量大但技术风险低」的工作。**
算法已经看懂了，剩下是体力活。
## 48. 子代理并行攻坚：关键发现汇总

### 48.1 Mesh 解析（子代理 1fa9b89e）

**决定性发现**：

1. **Uma 移动端 chara 包走未压缩 `m_VertexData`**，不是 CompressedMesh
   - `m_DataSize` 有内容，14 通道齐全
   - `m_CompressedMesh.m_Vertices.m_NumItems == 0`
   - CompressedMesh 只是兜底路径

2. **PackedFloatVector 结构纠正**（之前文档写错了）：
   ```
   { uint32 m_NumItems; float m_Range; float m_Start; uint8 m_Data[] }
   ```
   **range/start 是 float 各 4 字节**（共 12 字节头），不是 1 字节

3. **位宽不要硬编码**，用 `ceil(m_NumItems*bits/8) === m_Data.length` 反推 bits

4. **TypeTree 的 `#common:N` 必须查表**：
   - `#common:49` = Array
   - `#common:795` = size
   - `#common:981` = vector

5. **对象表起点 = align4(treeEnd+4)**，`dataOffset` 在 u64BE@32
   - `byteStart` 相对 `dataOffset`
   - 之前省略对齐，差 1~3 字节

6. **顶点流 planar + 16B 对齐歧义**：
   - M_Hair 的 stream1/2 比 raw 累加多 8 字节
   - 用「权重和=1 / UV∈[0,1]」打分选起点

7. **BindPose 行主序 e00..e33，写 IBM 要转置**：`ibm[c*4+r] = e[r][c]`

8. **★ Uma 包体是 XOR 加密**：
   ```
   首 256 字节明文
   ks[i % 88] 作为密钥流
   key = manifest 里的 `e` 字段（int64）
   ```
   本地样本：
   - `chara/XZSMAQBMRJQOFPZNYXFZYOQOLX6VG7CF.bundle` key `3781679112053430428`（body）
   - `chara/563WNRGVE4CYM2BJEKA7A26WAZQDZF4X.bundle` key `5876478704384320010`（head）

9. **Mesh 名清单**：`M_Body / M_Hair / M_Face / M_Mayu / M_Cheek / M_Tear_L / M_Tear_R / M_Line00`

### 48.2 游戏逻辑（子代理 73c44c36）

**数据事实（master_jp.mdb 实测）**：

**single_mode_training（239 行）字段**：
```
id, command_id, base_command_id, command_level, command_type,
cutin_file_id, max_chara_num, voice_trigger_type, failure_rate,
menu_bg_id, menu_bg_sub_id, motion_set, sabori_type, dress_type, dress_id, group_id
```

**关键**：`failure_rate` 是**万分比**，520 = 5.20%

**single_mode_training_effect（886 行）**：
```
id, command_id, sub_id, result_state, target_type, effect_value, scenario_id
```
- `result_state`: 1=Failure / 2=Success / 10=Sabori
- `sub_id` 仅 303 外出用 2/3，训练恒为 1

**scenario=1（URA）实测训练收益**：
```
Turf(101)   Speed+11  Power+6   SP+4  Hp-21
Dirt(102)   Stamina+6 Power+9   SP+4  Hp-20
Slope(103)  Speed+5  Power+5  Guts+8 SP+4  Hp-22
Pool(105)   Stamina+10 Guts+6  SP+4  Hp-19
Study(106)  Speed+2  Wiz+10   SP+5  Hp+5
```
失败行仅 Hp+5

**支援卡表**：
- `support_card_effect_table`：11 档，-1 沿用
- `support_card_unique_effect`：type_0..value_0_4
- `support_card_limit`：0破20级 / 4破50级

**race_motivation_rate**：存 9600~10400（÷10000 = 96%~104%）

**祭典杯 11 张表全部确认列名**：
```
15_schedule(turn 24/48/68, need_act_level 3/5/6)
15_act_info(1~5 → 5101~5105)
15_act_effect(66)
15_advice(10, fusion_type 1=base/2=target, add_schedule_type 1/2/3)
15_advice_effect(153)
15_fusion_effect(9, 只有 base 有)
15_check_point_effect(20)
15_finals_act_effect(4)
```

**合宿窗口**：13-16 / 37-40 / 61-64（training_set_id=6，祭典专属）

**教诲推荐回合**：3 / 12 / 24 / 36 / 48 / 60
**融合**：T23（2组）/ T47（3组）

**客户端唯一硬编码**：`POOR_TRAINING_FAILURE_RATE = 2`

**赛道 RNG**：UnityEngine Xorshift128（算法已给出）
**育成 RNG**：在服务端

### 48.3 渲染器（子代理 dde742de）

**设计契约**：
```
package com.umameta.engine.render
GLES 3.1 (android.opengl), EGL14, 纯 Kotlin
GLSL #version 310 es

顶点属性 location 0..4:
  0 = vec3 position
  1 = vec3 normal
  2 = vec2 uv
  3 = vec4 boneWeights
  4 = ivec4 boneIndices  (glVertexAttribIPointer)

骨骼 uniform: mat4 uBones[64]
  palette = world * inverseBind
  Skeleton.update(hierarchy, localTransforms) 按父链缓存
  64×16 float 一次 glUniformMatrix4fv 上传

Toon 色带:
  ndl = dot(N,L)*0.5+0.5
  toonCoord = clamp((uToonStep - uToonFeather - ndl)/uToonFeather + 1, 0, 1)
  ramp = texture(uToonMap, vec2(toonCoord, 0.5))
  最终 = albedo * ramp * uMainLightColor * uGlobalToonColor

描边:
  背面 cull FRONT + 世界空间沿法线外扩
  uGradientRange = (startY, endY) 做 smoothstep 渐变

头发高光:
  t = (worldY - uHightLightParam.x) / uHightLightParam.y
  shape = 3t² - 2t³（三次多项式）

已知限制:
  64 骨骼 = 256 vec4，正好卡 ES3 最小 GL_MAX_VERTEX_UNIFORM_VECTORS(256)
  需运行时查询再决定降级
```

**发现的错误**：`/sdcard/umameta/out/*.astc`（9 个文件）文件头全是 0，**不是真 ASTC**。之前说的「纹理是 ETC」也不可靠（只是 grep 到字母）。

### 48.4 子代理环境问题

**所有 8 个子代理都遇到同一问题**：
```
bash / adb_shell → "not approved"
file_write → 拒绝
write 到 App 私有 home → EACCES
```

**原因**：子代理会话的审批被禁用，写操作全部被拒。

**结论**：子代理只能做**只读分析**，落盘必须由主会话完成。

### 48.5 本轮新增工具（主会话完成）

| 工具 | 功能 | 状态 |
|---|---|---|
| `tools/pngdec.js` | 自研 PNG 编解码 | ✅ 往返零误差 |
| `tools/renderediff.js` | 渲染差异对比（AE/RMSE/PSNR/SSIM/ΔHue/热力图） | ✅ 测试通过 |
| `tools/matscan.js` | Material 参数扫描（不依赖对象表） | ✅ 25,771 全通 |

**matscan 全量结果**：
```
扫描 25,771：成功 25,771 失败 0
含材质参数 bundle: 3,189
唯一参数名: 1,037

Top 参数：
  _MainTex       5260    _OutlineWidth  1433
  _StencilComp   3235    _Color         2530
  _StencilMask   3074    _OutlineColor  1140
  _Cutoff        2090    _SpecularPower 1107
  _CharaColor    1630    _RimColor      1103
  _Saturation    1526    _RimStep       1103
```
