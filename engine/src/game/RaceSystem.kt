package game

import kotlin.math.floor

data class RaceTuning(val opponentBase: Double = 700.0, val opponentSpread: Double = 220.0)

data class RaceResult(
    val programId: Int, val rank: Int, val score: Double, val motivationCoef: Double,
    val fansGained: Int, val rewards: Map<String, Double>, val log: List<String>
)

/**
 * 比赛系统：名次/奖励正式服是服务端下发，这里做等价模拟
 * 心情系数来自 race_motivation_rate（×10000 定点），同时乘进五维
 */
class RaceSystem(private val repo: MasterRepository, private val tuning: RaceTuning = RaceTuning()) {

    fun motivationCoefficient(motivation: Int) = repo.motivationCoef(motivation)

    fun simulate(state: CharaState, programId: Int, mods: ModifierSet = ModifierSet(),
                 extraRaceBonus: Double = 0.0, rng: Rng): RaceResult {
        val coef = motivationCoefficient(state.motivation)
        val raceBonus = mods.pct(SupportCardEffectType.RaceBonus) + extraRaceBonus
        val base = state.sumStats().toDouble() * coef
        val score = base * (1.0 + raceBonus / 100.0)

        val opponents = ArrayList<Double>(17)
        for (i in 0 until 17) opponents.add(tuning.opponentBase + rng.nextDouble() * tuning.opponentSpread)
        val rank = (1 + opponents.count { it > score }).coerceIn(1, 18)

        val program = repo.program(programId)
        val fanSetId = program?.i("fan_set_id", 0) ?: 0
        val rewardSetId = program?.i("reward_set_id", 0) ?: 0

        val fans = repo.fanRows(fanSetId).firstOrNull { it.i("order") == rank }?.i("fan_count") ?: 0
        val rewards = LinkedHashMap<String, Double>()
        for (r in repo.rewardRows(rewardSetId)) {
            val min = r.i("order_min", 1); val max = r.i("order_max", 18)
            if (rank in min..max) {
                val key = "type" + r.i("reward_type")
                rewards[key] = (rewards[key] ?: 0.0) + r.d("bonus")
            }
        }
        val lines = listOf(
            "心情系数 ${"%.4f".format(coef)}（心情 ${state.motivation}）",
            "战力 ${"%.1f".format(score)} → 第 $rank 名",
            "粉丝 +$fans 奖励 $rewards")
        Log.i("Race", "program=$programId ${lines.joinToString(" / ")}")
        return RaceResult(programId, rank, score, coef, fans, rewards, lines)
    }

    fun apply(state: CharaState, result: RaceResult): CharaState {
        val spGain = floor(result.rewards["type30"] ?: 0.0).toInt()
        return state.copy(fan = state.fan + result.fansGained, skillPoint = state.skillPoint + spGain)
    }
}
