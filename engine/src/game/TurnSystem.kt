package game

/**
 * 回合系统：1 基回合（master.mdb 也是 1 基）
 * 78 回合（部分剧本 67/69/72）
 * 合宿 13-16 / 37-40 / 61-64（training_set_id=6 祭典专属）
 */
class TurnSystem(private val repo: MasterRepository, val scenarioId: Int) {

    val totalTurns: Int = repo.scenarioTotalTurn(scenarioId)
    val campWindows: List<IntRange> = listOf(13..16, 37..40, 61..64)
    val adviceTurns: List<Int> = repo.festaAdviceRecommendTurns().ifEmpty { listOf(3, 12, 24, 36, 48, 60) }

    private val uraStart: Int get() = totalTurns - 5

    fun phase(turn: Int): String = when {
        turn <= 24 -> "Junior"
        turn <= 48 -> "Classic"
        turn <= 72 -> "Senior"
        else -> "URA"
    }

    fun isCamp(turn: Int) = campWindows.any { turn in it }
    fun isUra(turn: Int) = turn >= uraStart
    fun isUraTraining(turn: Int) = isUra(turn) && (turn - uraStart) % 2 == 0
    fun isUraRace(turn: Int) = isUra(turn) && (turn - uraStart) % 2 == 1
    fun isAdviceTurn(turn: Int) = adviceTurns.contains(turn)

    /** 休息：优先用 701(Holiday) 的效果行，否则按体力上限的 50% 回 */
    fun rest(state: CharaState): Pair<CharaState, List<String>> {
        val effects = repo.restEffects(scenarioId)
        val hpGain = effects.filter { it.first == GainParameterType.Hp }.sumOf { it.second }
        val delta = if (hpGain != 0) hpGain else (state.maxHp / 2)
        val hp = (state.hp + delta).coerceAtMost(state.maxHp)
        Log.i("Turn", "T${state.turn} 休息 体力 +$delta → $hp/${state.maxHp}")
        return state.copy(hp = hp) to listOf("休息：体力 +$delta")
    }

    fun advance(state: CharaState, rng: Rng): TurnEvent {
        val next = state.turn + 1
        if (next > totalTurns) {
            return TurnEvent(totalTurns, "End", TurnKind.Finished, listOf("育成结束，共 $totalTurns 回合"))
        }
        val msgs = ArrayList<String>()
        var kind = TurnKind.Training

        if (isCamp(next)) {
            kind = TurnKind.Camp
            msgs.add("合宿回合（training_set_id=6），5 个训练位转演目排练")
        }
        if (isAdviceTurn(next)) msgs.add("教诲推荐窗口（advice_recommend）")
        if (next == 11) msgs.add("合宿前提示（BEFORE_SUMMER_CAMP_TIPS_TURN）")
        if (next == 23 || next == 47) {
            kind = TurnKind.Fusion
            msgs.add("教诲融合时点（${if (next == 23) 2 else 3} 组）")
        }
        if (next == 24 || next == 48 || next == 68) {
            kind = TurnKind.Checkpoint
            msgs.add("进度汇报会检查点")
        }
        if (isUra(next)) {
            kind = if (isUraRace(next)) TurnKind.Race else TurnKind.Ura
            msgs.add(if (isUraRace(next)) "URA 决赛比赛回合" else "URA 排练回合")
        }

        var moodDelta = 0
        if (rng.chance(8.0)) { moodDelta = -1; msgs.add("随机事件：心情 -1") }
        else if (rng.chance(8.0)) { moodDelta = 1; msgs.add("随机事件：心情 +1") }

        Log.i("Turn", "T$next ${phase(next)} $kind $msgs")
        return TurnEvent(next, phase(next), kind, msgs, motivationDelta = moodDelta)
    }
}
