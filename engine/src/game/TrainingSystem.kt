package game

import kotlin.math.floor

/**
 * 训练系统：基础值来自 single_mode_training_effect，失败率来自 single_mode_training.failure_rate
 * 加成 = 支援卡词条 + 剧本效果
 * 全程 Double 计算，落地时 floor
 */
class TrainingSystem(private val repo: MasterRepository) {

    fun buildParams(
        state: CharaState,
        type: TrainingType,
        level: Int,
        mods: ModifierSet,
        charaEffectPoints: Int = 0
    ): TrainingParams {
        val commandId = type.commandId
        val effects = repo.trainingEffects(commandId, state.scenarioId, TrainingResultType.Success.state)
        val baseGain = LinkedHashMap<GainParameterType, Int>()
        var hpCost = 0
        for ((p, v) in effects) {
            if (p == GainParameterType.Hp) hpCost += v
            else baseGain[p] = (baseGain[p] ?: 0) + v
        }

        val hpDown = mods.pct(SupportCardEffectType.HpConsumptionDown)
        val finalHp = if (hpCost < 0 && hpDown > 0.0)
            -floor(-hpCost * (1.0 - hpDown / 100.0)).toInt() else hpCost

        // 失败率：万分比 → 百分比
        var rate = repo.trainingFailureRaw(commandId, level) / 100.0
        rate -= mods.pct(SupportCardEffectType.FailureRateDown)
        rate -= charaEffectPoints * GameConstants.POOR_TRAINING_FAILURE_RATE
        rate += moodFailureDelta(state.motivation)
        rate = rate.coerceIn(0.0, 100.0)

        val statBonus = LinkedHashMap<GainParameterType, Double>()
        statBonus[GainParameterType.Speed] = mods.pct(SupportCardEffectType.SpeedBonus)
        statBonus[GainParameterType.Stamina] = mods.pct(SupportCardEffectType.StaminaBonus)
        statBonus[GainParameterType.Power] = mods.pct(SupportCardEffectType.PowerBonus)
        statBonus[GainParameterType.Guts] = mods.pct(SupportCardEffectType.GutsBonus)
        statBonus[GainParameterType.Wiz] = mods.pct(SupportCardEffectType.WizBonus)

        Log.d("Train", "参数 cmd=$commandId lv=$level 基础=$baseGain 体力=$finalHp 失败率=${fmt(rate)}%")
        return TrainingParams(
            type = type, hpCost = finalHp, baseGain = baseGain, failureRate = rate,
            commandId = commandId, level = level,
            trainingEffectPercent = mods.pct(SupportCardEffectType.TrainingEffect),
            statBonusPercent = statBonus,
            skillPointBonusPercent = mods.pct(SupportCardEffectType.SkillPointBonus)
        )
    }

    /** 心情对失败率的偏差：1绝不佳 +4 / 2不佳 +2 / 3普通 0 / 4佳 -2 / 5绝佳 -4 */
    fun moodFailureDelta(motivation: Int): Double = ((3 - motivation) * 2).toDouble()

    fun execute(params: TrainingParams, state: CharaState, rng: Rng): TrainingResult {
        val lines = ArrayList<String>()
        val roll = rng.nextDouble() * 100.0
        val success = roll >= params.failureRate
        lines.add("掷骰 roll=${fmt(roll)} 失败率=${fmt(params.failureRate)} → " + if (success) "成功" else "失败")

        if (success) {
            val gain = LinkedHashMap<GainParameterType, Int>()
            for ((p, base) in params.baseGain) {
                val v = when {
                    Params.isStat(p) -> percentFloor(base.toDouble(),
                        params.trainingEffectPercent, params.statBonusPercent[p] ?: 0.0)
                    p == GainParameterType.SkillPoint -> percentFloor(base.toDouble(), params.skillPointBonusPercent)
                    else -> base
                }
                if (v != 0) gain[p] = v
            }
            val sp = gain[GainParameterType.SkillPoint] ?: 0
            lines.add("收益 $gain 体力 ${params.hpCost} SP +$sp")
            return TrainingResult(success, params.type, params, gain, params.hpCost, sp, roll, lines)
        }

        val failEffects = repo.trainingEffects(params.commandId, state.scenarioId, TrainingResultType.Failure.state)
        val failHp = failEffects.filter { it.first == GainParameterType.Hp }.sumOf { it.second }
        val hpDelta = if (failEffects.isEmpty()) params.hpCost else failHp
        lines.add("失败：无属性收益，体力 ${if (hpDelta >= 0) "+" else ""}$hpDelta")
        return TrainingResult(false, params.type, params, emptyMap(), hpDelta, 0, roll, lines)
    }

    fun apply(state: CharaState, result: TrainingResult): CharaState {
        var s = state
        for ((p, v) in result.gain) {
            if (Params.isStat(p)) s = s.withStat(p, (s.stat(p) + v).coerceIn(0, 2000))
        }
        val sp = (s.skillPoint + result.spDelta).coerceAtLeast(0)
        val hp = (s.hp + result.hpDelta).coerceIn(0, s.maxHp)
        if (hp == 0) Log.w("Train", "体力归零，下回合应强制休息")
        return s.copy(hp = hp, skillPoint = sp)
    }

    private fun fmt(v: Double) = "%.2f".format(v)
}
