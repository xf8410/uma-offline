package game

import kotlin.math.floor

/** 训练类型：枚举名必须与 command_id 对齐，不能按数字顺序 */
enum class TrainingType(val commandId: Int, val label: String) {
    Turf(101, "速度"),
    Pool(105, "耐力"),
    Dirt(102, "力量"),
    Slope(103, "根性"),
    Study(106, "智力");

    companion object {
        fun ofCommandId(id: Int): TrainingType? = values().firstOrNull { it.commandId == id }
    }
}

enum class TrainingCommandId(val id: Int) {
    Turf(101), Dirt(102), Slope(103), Pool(105), Study(106),
    Feed(108), Rest(701), Outing1(301), Outing3(303),
    FestaAct1(5101), FestaAct2(5102), FestaAct3(5103), FestaAct4(5104), FestaAct5(5105)
}

/** GainParameterType：1-based，与 ParameterType(0-based) 不同 */
enum class GainParameterType(val id: Int) {
    Speed(1), Stamina(2), Power(3), Guts(4), Wiz(5),
    Hp(10), MaxHp(11), Motivation(20), SkillPoint(30), Fan(40),
    MaxSpeed(51), MaxStamina(52), MaxPower(53), MaxGuts(54), MaxWiz(55);

    companion object {
        fun of(id: Int): GainParameterType? = values().firstOrNull { it.id == id }
    }
}

object Params {
    val STATS = listOf(
        GainParameterType.Speed, GainParameterType.Stamina, GainParameterType.Power,
        GainParameterType.Guts, GainParameterType.Wiz
    )
    fun isStat(p: GainParameterType) = STATS.contains(p)
}

enum class ScenarioId(val id: Int, val label: String) {
    URA(1, "URA"), TeamRace(2, "队伍赛"), Live(3, "Live"), Free(4, "自由"), Venus(5, "女神"),
    Arc(6, "Arc"), Sport(7, "运动"), Cook(8, "料理"), Mecha(9, "机甲"), Legend(10, "传说"),
    Pioneer(11, "岛"), Onsen(12, "温泉"), Breeders(13, "育马者"), Ramen(14, "拉面"), Festa(15, "祭典杯");

    companion object {
        fun of(id: Int): ScenarioId = values().firstOrNull { it.id == id } ?: URA
    }
}

enum class TrainingResultType(val state: Int) {
    None(0), Failure(1), Success(2), Sabori(10)
}

/** 支援卡词条 1~32 官方 cat=151，33/41 为扩展 */
enum class SupportCardEffectType(val id: Int, val cn: String) {
    None(0, "无"),
    Friendship(1, "友情加成"), Motivation(2, "干劲效果"),
    SpeedBonus(3, "速度加成"), StaminaBonus(4, "耐力加成"), PowerBonus(5, "力量加成"),
    GutsBonus(6, "根性加成"), WizBonus(7, "智力加成"), TrainingEffect(8, "训练效果加成"),
    InitSpeed(9, "初期速度"), InitStamina(10, "初期耐力"), InitPower(11, "初期力量"),
    InitGuts(12, "初期根性"), InitWiz(13, "初期智力"), InitFriendship(14, "初期羁绊"),
    RaceBonus(15, "比赛加成"), FanBonus(16, "粉丝加成"), HintLevel(17, "提示等级"),
    HintRate(18, "提示发生率"), GoodTrainingRate(19, "得意率"),
    SpeedLimit(20, "速度上限"), StaminaLimit(21, "耐力上限"), PowerLimit(22, "力量上限"),
    GutsLimit(23, "根性上限"), WizLimit(24, "智力上限"),
    EventRecovery(25, "事件回复量"), EventEffect(26, "事件效果"),
    FailureRateDown(27, "失败率下降"), HpConsumptionDown(28, "体力消耗下降"),
    MinigameEffect(29, "小游戏效果"), SkillPointBonus(30, "技能Pt加成"),
    WizRecovery(31, "智力友情回复"), InitSkillPoint(32, "初期技能Pt"),
    HintGainCount(33, "提示获得数"), AllParameter(41, "全属性");

    companion object {
        fun of(id: Int): SupportCardEffectType = values().firstOrNull { it.id == id } ?: None
    }
}

data class CharaState(
    val hp: Int, val maxHp: Int,
    val motivation: Int,
    val speed: Int, val stamina: Int, val power: Int, val guts: Int, val wiz: Int,
    val skillPoint: Int, val fan: Int,
    val turn: Int, val scenarioId: Int
) {
    fun stat(p: GainParameterType): Int = when (p) {
        GainParameterType.Speed -> speed
        GainParameterType.Stamina -> stamina
        GainParameterType.Power -> power
        GainParameterType.Guts -> guts
        GainParameterType.Wiz -> wiz
        else -> 0
    }
    fun withStat(p: GainParameterType, v: Int): CharaState = when (p) {
        GainParameterType.Speed -> copy(speed = v)
        GainParameterType.Stamina -> copy(stamina = v)
        GainParameterType.Power -> copy(power = v)
        GainParameterType.Guts -> copy(guts = v)
        GainParameterType.Wiz -> copy(wiz = v)
        else -> this
    }
    fun sumStats() = speed + stamina + power + guts + wiz
    fun brief() = "T$turn hp=$hp/$maxHp 心情=$motivation 速$speed 耐$stamina 力$power 根$guts 智$wiz SP=$skillPoint 粉丝=$fan"
}

data class TrainingParams(
    val type: TrainingType,
    val hpCost: Int,
    val baseGain: Map<GainParameterType, Int> = emptyMap(),
    val failureRate: Double = 0.0,
    val commandId: Int = 0,
    val level: Int = 1,
    val trainingEffectPercent: Double = 0.0,
    val statBonusPercent: Map<GainParameterType, Double> = emptyMap(),
    val skillPointBonusPercent: Double = 0.0
)

data class TrainingResult(
    val success: Boolean,
    val type: TrainingType,
    val params: TrainingParams,
    val gain: Map<GainParameterType, Int> = emptyMap(),
    val hpDelta: Int = 0,
    val spDelta: Int = 0,
    val roll: Double = 0.0,
    val log: List<String> = emptyList()
)

enum class TurnKind { Training, Camp, Checkpoint, Fusion, Race, Ura, Finished }

data class CheckpointResult(
    val scheduleId: Int, val turn: Int, val needLevel: Int, val minActLevel: Int,
    val passed: Boolean, val messages: List<String> = emptyList()
)

data class TurnEvent(
    val turn: Int, val phase: String, val kind: TurnKind,
    val messages: List<String> = emptyList(),
    val checkpoint: CheckpointResult? = null,
    val motivationDelta: Int = 0
)

data class ModifierSet(
    val percent: Map<SupportCardEffectType, Double> = emptyMap(),
    val flat: Map<SupportCardEffectType, Double> = emptyMap()
) {
    fun pct(t: SupportCardEffectType) = percent[t] ?: 0.0
    fun flatOf(t: SupportCardEffectType) = flat[t] ?: 0.0
    fun plus(o: ModifierSet): ModifierSet {
        if (o.percent.isEmpty() && o.flat.isEmpty()) return this
        val p = LinkedHashMap<SupportCardEffectType, Double>(percent)
        for ((k, v) in o.percent) p[k] = (p[k] ?: 0.0) + v
        val f = LinkedHashMap<SupportCardEffectType, Double>(flat)
        for ((k, v) in o.flat) f[k] = (f[k] ?: 0.0) + v
        return ModifierSet(p, f)
    }
}

/** 客户端硬编码常量（非 master 表） */
object GameConstants {
    const val MAX_HP_BASE = 100
    const val TOTAL_TURN_DEFAULT = 78
    const val POOR_TRAINING_FAILURE_RATE = 2.0
    val TURN_BY_SCENARIO = mapOf(
        1 to 78, 2 to 78, 3 to 78, 4 to 72, 5 to 78, 6 to 78, 7 to 69,
        8 to 78, 9 to 78, 10 to 78, 11 to 78, 12 to 72, 13 to 78, 14 to 67, 15 to 78
    )
    val MOTIVATION_FALLBACK = mapOf(1 to 0.96, 2 to 0.98, 3 to 1.00, 4 to 1.02, 5 to 1.04)
}

/** Unity Xorshift128（赛道 RNG 同款） */
class Rng(seed: Long) {
    private var x: Long = if ((seed and MASK) == 0L) 1L else seed and MASK
    private var y: Long = 842502087L
    private var z: Long = 3579807591L
    private var w: Long = 273326509L
    private fun nextUInt(): Long {
        val t = (x xor ((x shl 11) and MASK)) and MASK
        x = y; y = z; z = w
        w = (w xor (w ushr 19) xor t xor (t ushr 8)) and MASK
        return w
    }
    fun nextDouble(): Double = nextUInt().toDouble() / 4294967296.0
    fun range(min: Int, maxExclusive: Int): Int =
        if (maxExclusive <= min) min else min + (nextUInt() % (maxExclusive - min).toLong()).toInt()
    fun chance(percent: Double) = nextDouble() * 100.0 < percent
    fun pick(n: Int) = if (n <= 1) 0 else range(0, n)
    companion object { const val MASK = 0xFFFFFFFFL }
}

object Log {
    var enabled = true
    var minLevel = 2
    fun d(tag: String, msg: String) = emit(1, tag, msg)
    fun i(tag: String, msg: String) = emit(2, tag, msg)
    fun w(tag: String, msg: String) = emit(3, tag, msg)
    private fun emit(level: Int, tag: String, msg: String) {
        if (enabled && level >= minLevel) println("[$tag] $msg")
    }
}

fun Map<String, Any?>.i(key: String, def: Int = 0): Int {
    val v = this[key] ?: return def
    return when (v) {
        is Int -> v; is Long -> v.toInt(); is Short -> v.toInt(); is Byte -> v.toInt()
        is Double -> v.toInt(); is Float -> v.toInt()
        is String -> v.trim().toIntOrNull() ?: def; else -> def
    }
}
fun Map<String, Any?>.d(key: String, def: Double = 0.0): Double {
    val v = this[key] ?: return def
    return when (v) {
        is Double -> v; is Float -> v.toDouble(); is Int -> v.toDouble(); is Long -> v.toDouble()
        is String -> v.trim().toDoubleOrNull() ?: def; else -> def
    }
}
fun Map<String, Any?>.s(key: String, def: String = ""): String = this[key]?.toString() ?: def

fun percentFloor(base: Double, vararg pcts: Double): Int {
    var m = 1.0
    for (p in pcts) m *= (1.0 + p / 100.0)
    return floor(base * m).toInt()
}
