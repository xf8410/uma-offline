package game

/**
 * 祭典杯（ScenarioId = 15，Festa）
 * 数据：single_mode_15_schedule / act_info / act_effect / advice / advice_effect
 *       / fusion_effect / check_point_effect / finals_act_effect / advice_recommend
 */
object FestaConstants {
    const val ACT_GAUGE_LIMIT = 5
    const val MAX_ADVICE_COUNT = 5
    const val BEFORE_SUMMER_CAMP_TIPS_TURN = 11
    const val FIRST_ATTACH_ADVICE_TIPS_TURN = 3
    const val EFFECT_TYPE_ADD_TRAINING = 8
    val FUSION_TURNS = listOf(23, 47)
    val FUSION_COUNTS = listOf(2, 3)
    val CHECKPOINT_TURNS = listOf(24, 48, 68)
}

enum class AdviceState(val v: Int) {
    OwendNoFusion(0), OwnedWithFusion(1), NotOwned(2), Fusion(3)
}

enum class ActTrainingState(val v: Int) {
    Unavailable(0), NormalAvailable(1), AlwaysAvailable(2)
}

data class FestaAct(
    val actType: Int, val trainingType: TrainingType,
    var gauge: Int = 0, var level: Int = 1, var adviceId: Int = 0,
    var state: ActTrainingState = ActTrainingState.Unavailable
)

class FestaSystem(private val repo: MasterRepository) {

    val acts = ArrayList<FestaAct>()
    val adviceStates = LinkedHashMap<Int, AdviceState>()
    var trainLevelBonus = 0
    var bigSuccess = 0
    var checkPointRaceBonus = 0.0

    private val actEffects = repo.festaActEffects()
    private val advices = repo.festaAdvices()
    private val fusionEffects = repo.festaFusionEffects()
    private val schedule = repo.festaSchedule()

    fun init() {
        acts.clear()
        val mapping = listOf(
            TrainingType.Turf to 5101, TrainingType.Pool to 5102, TrainingType.Dirt to 5103,
            TrainingType.Slope to 5104, TrainingType.Study to 5105)
        val info = repo.festaActInfo()
        for (i in mapping.indices) {
            val actType = i + 1
            val cmd = info.firstOrNull { it.i("act_type", actType) == actType }?.i("command_id", mapping[i].second)
                ?: mapping[i].second
            acts.add(FestaAct(actType, TrainingType.ofCommandId(cmd) ?: mapping[i].first))
        }
        if (advices.isEmpty()) {
            for (a in listOf(101, 201, 301, 401, 501)) adviceStates[a] = AdviceState.OwendNoFusion
            for (a in listOf(601, 701, 801, 901, 1001)) adviceStates[a] = AdviceState.NotOwned
        } else {
            for (a in advices) {
                adviceStates[a.i("id")] = if (a.i("fusion_type", 1) == 1)
                    AdviceState.OwendNoFusion else AdviceState.NotOwned
            }
        }
        Log.i("Festa", "初始化 ${acts.size} 个演目，教诲 ${adviceStates.size} 个")
    }

    fun actOf(type: TrainingType) = acts.firstOrNull { it.trainingType == type }

    fun gainGauge(type: TrainingType, amount: Int = 1): List<String> {
        val a = actOf(type) ?: return emptyList()
        a.gauge += amount
        val msgs = ArrayList<String>()
        if (a.gauge >= FestaConstants.ACT_GAUGE_LIMIT) {
            a.gauge = FestaConstants.ACT_GAUGE_LIMIT
            a.state = ActTrainingState.NormalAvailable
            msgs.add("演目${a.actType} 槽满，排练可用")
        }
        return msgs
    }

    /** 落点三则：Lv 最低 → 槽最低 → 类型序 */
    fun gainLowest(count: Int) {
        repeat(count) {
            val target = acts.minWithOrNull(compareBy({ it.level }, { it.gauge }, { it.actType })) ?: return
            target.gauge += 1
            if (target.gauge >= FestaConstants.ACT_GAUGE_LIMIT) {
                target.gauge = FestaConstants.ACT_GAUGE_LIMIT
                target.state = ActTrainingState.NormalAvailable
            }
        }
    }

    fun onRace(isTarget: Boolean) = gainLowest(if (isTarget) 4 else 1)
    fun onRestOrOuting() = gainLowest(1)

    fun onActTraining(type: TrainingType, success: Boolean): List<String> {
        val a = actOf(type) ?: return emptyList()
        if (!success) return listOf("排练失败：演目 Lv 与槽均不变")
        a.level += 1
        a.gauge = 0
        a.state = ActTrainingState.Unavailable
        Log.i("Festa", "演目${a.actType} 排练成功 → Lv${a.level}")
        return listOf("演目${a.actType} Lv → ${a.level}，槽清零")
    }

    fun actEffectAt(level: Int): Map<Int, Double> {
        val out = LinkedHashMap<Int, Double>()
        for (row in actEffects) {
            if (row.i("level") != level) continue
            val t = row.i("effect_type")
            out[t] = (out[t] ?: 0.0) + firstNonZero(row)
        }
        return out
    }

    fun adviceEffectAt(adviceId: Int, level: Int): Map<Int, Double> {
        val out = LinkedHashMap<Int, Double>()
        for (row in repo.festaAdviceEffects(adviceId)) {
            if (row.i("level") != level) continue
            val t = row.i("effect_type")
            out[t] = (out[t] ?: 0.0) + firstNonZero(row)
        }
        return out
    }

    /** 融合：T23 两组（601/701）、T47 三组（801/901/1001） */
    fun fuse(turn: Int): List<String> {
        val idx = FestaConstants.FUSION_TURNS.indexOf(turn)
        if (idx < 0) return emptyList()
        val count = FestaConstants.FUSION_COUNTS[idx]
        val targets = if (turn == 23) listOf(601, 701) else listOf(801, 901, 1001)
        val bases = adviceStates.filter { (id, st) ->
            id in listOf(101, 201, 301, 401, 501) && st == AdviceState.OwendNoFusion
        }.keys.take(count)

        val msgs = ArrayList<String>()
        for (i in bases.indices) {
            val base = bases[i]
            val target = targets.getOrElse(i) { targets.last() }
            adviceStates[base] = AdviceState.OwnedWithFusion
            if (adviceStates.containsKey(target)) adviceStates[target] = AdviceState.OwnedWithFusion
            val extra = repo.festaFusionEffects(base).sumOf { firstNonZero(it) }
            msgs.add("融合：$base + $target（附加效果合计 $extra）")
        }
        return msgs
    }

    fun checkpoint(turn: Int): CheckpointResult? {
        val row = schedule.firstOrNull { it.i("turn_num") == turn }
        val need = row?.i("need_act_level", 0) ?: when (turn) { 24 -> 3; 48 -> 5; 68 -> 6; else -> 0 }
        if (need == 0) return null
        val scheduleId = row?.i("id", FestaConstants.CHECKPOINT_TURNS.indexOf(turn) + 1)
            ?: (FestaConstants.CHECKPOINT_TURNS.indexOf(turn) + 1)
        val minLv = acts.minOfOrNull { it.level } ?: 0
        val passed = minLv >= need
        val msgs = ArrayList<String>()
        for (eff in repo.festaCheckPointEffects(scheduleId, if (passed) 2 else 1)) {
            val t = eff.i("effect_type")
            val v = firstNonZero(eff)
            if (t == 204) checkPointRaceBonus += v
            msgs.add("检查点奖励 type=$t value=$v")
        }
        if (passed) { bigSuccess += 1; trainLevelBonus += 1; msgs.add("大成功：train_level_bonus +1") }
        Log.i("Festa", "检查点 T$turn 需要 Lv$need 实际 Lv$minLv → ${if (passed) "大成功" else "成功"}")
        return CheckpointResult(scheduleId, turn, need, minLv, passed, msgs)
    }

    fun finalsEffect(): Map<Int, Double> {
        val out = LinkedHashMap<Int, Double>()
        for (row in repo.festaFinalsEffects()) {
            val t = row.i("effect_type")
            out[t] = (out[t] ?: 0.0) + firstNonZero(row)
        }
        return out
    }

    /** effect_value_1..4 取第一个非零（分槽存值） */
    fun firstNonZero(row: Map<String, Any?>): Double {
        for (k in listOf("effect_value_1", "effect_value_2", "effect_value_3", "effect_value_4")) {
            val v = row.d(k, 0.0)
            if (v != 0.0) return v
        }
        return 0.0
    }

    fun snapshot(): String = acts.joinToString(" | ") {
        "演目${it.actType}(${it.trainingType.label}) Lv${it.level} 槽${it.gauge}/${FestaConstants.ACT_GAUGE_LIMIT}"
    }
}
