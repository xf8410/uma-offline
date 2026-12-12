package game

import kotlin.math.floor

data class SupportCard(
    val id: Int, val charaId: Int, val rarity: Int, val level: Int, val limitBreak: Int,
    val cardType: Int, val commandId: Int,
    val effectRows: List<Map<String, Any?>> = emptyList(),
    val uniqueRows: List<Map<String, Any?>> = emptyList(),
    val uniqueType: Int = 0,
    val uniqueValues: List<Int> = emptyList()
) {
    var friendship: Int = 0
    fun bestTraining(): TrainingType? = TrainingType.ofCommandId(commandId)
}

data class ModifierContext(
    val trainingType: TrainingType? = null,
    val participantCount: Int = 0,
    val cardTypeCount: Int = 0,
    val isFriendshipTraining: Boolean = false,
    val hpRatio: Double = 1.0,
    val trainedLevelSum: Int = 0
)

class SupportCardSystem(private val repo: MasterRepository) {

    private val breakpoints = intArrayOf(0, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50)
    private val cols = arrayOf("init", "limit_lv5", "limit_lv10", "limit_lv15", "limit_lv20", "limit_lv25",
        "limit_lv30", "limit_lv35", "limit_lv40", "limit_lv45", "limit_lv50")

    fun load(cardId: Int, level: Int, limitBreak: Int): SupportCard? {
        val row = repo.supportCard(cardId) ?: run {
            Log.w("Card", "支援卡 $cardId 不存在"); return null
        }
        val effectTableId = row.i("effect_table_id", cardId)
        val uniqueId = row.i("unique_effect_id", 0)
        val uniques = if (uniqueId > 0) repo.supportCardUnique(uniqueId) else emptyList()
        val u0 = uniques.firstOrNull()
        val uType = u0?.i("type_0", 0) ?: 0
        val uVals = if (u0 == null) emptyList() else listOf(
            u0.i("value_0"), u0.i("value_0_1"), u0.i("value_0_2"), u0.i("value_0_3"), u0.i("value_0_4"))
        val maxLv = repo.supportCardMaxLevel(row.i("rarity", 1), limitBreak)
        val card = SupportCard(
            id = cardId, charaId = row.i("chara_id"), rarity = row.i("rarity", 1),
            level = level.coerceIn(1, maxLv), limitBreak = limitBreak,
            cardType = row.i("support_card_type", 1), commandId = row.i("command_id", 0),
            effectRows = repo.supportCardEffects(effectTableId), uniqueRows = uniques,
            uniqueType = uType, uniqueValues = uVals)
        Log.d("Card", "载入 card=$cardId rarity=${card.rarity} lv=${card.level}/$maxLv 固有=$uType$uVals")
        return card
    }

    /** -1 表示沿用上一档 */
    fun valueAt(row: Map<String, Any?>, level: Int): Double {
        var cur = 0.0
        var out = 0.0
        for (i in cols.indices) {
            val v = row.i(cols[i], -1)
            if (v >= 0) cur = v.toDouble()
            if (level >= breakpoints[i]) out = cur
        }
        return out
    }

    fun effectValues(card: SupportCard): Map<SupportCardEffectType, Double> {
        val out = LinkedHashMap<SupportCardEffectType, Double>()
        for (row in card.effectRows) {
            val t = SupportCardEffectType.of(row.i("type", 0))
            if (t == SupportCardEffectType.None) continue
            out[t] = (out[t] ?: 0.0) + valueAt(row, card.level)
        }
        return out
    }

    fun uniqueContribution(card: SupportCard, state: CharaState, ctx: ModifierContext): ModifierSet {
        val v = card.uniqueValues
        if (v.size < 2) return ModifierSet()
        val pct = LinkedHashMap<SupportCardEffectType, Double>()
        fun add(id: Int, value: Double) {
            if (id <= 0 || value == 0.0) return
            if (id == SupportCardEffectType.AllParameter.id) {
                for (s in listOf(3, 4, 5, 6, 7)) {
                    val t = SupportCardEffectType.of(s)
                    pct[t] = (pct[t] ?: 0.0) + value
                }
                return
            }
            val t = SupportCardEffectType.of(id)
            if (t != SupportCardEffectType.None) pct[t] = (pct[t] ?: 0.0) + value
        }
        when (card.uniqueType) {
            101 -> if (card.friendship >= v[0]) { add(v[1], v[2].toDouble()); if (v.size > 4) add(v[3], v[4].toDouble()) }
            102 -> if (card.friendship >= v[0] && card.bestTraining() != ctx.trainingType)
                add(SupportCardEffectType.TrainingEffect.id, v[1].toDouble())
            103 -> if (ctx.cardTypeCount >= v[0]) add(SupportCardEffectType.TrainingEffect.id, v[1].toDouble())
            104 -> {
                val steps = (state.fan / 10000).coerceAtMost(20)
                if (steps > 0) add(SupportCardEffectType.TrainingEffect.id, steps * v[1].toDouble())
            }
            105 -> if (ctx.cardTypeCount >= v[0]) add(SupportCardEffectType.AllParameter.id, v[1].toDouble())
            106 -> add(SupportCardEffectType.Friendship.id, (card.friendship / 20).coerceAtMost(v[0]) * v[1].toDouble())
            107 -> add(SupportCardEffectType.Friendship.id, (1.0 - ctx.hpRatio) * v[4].toDouble())
            108 -> add(SupportCardEffectType.TrainingEffect.id, (state.maxHp / 100.0) * v[4].toDouble() / 10.0)
            109 -> add(SupportCardEffectType.TrainingEffect.id, v[1].toDouble() / 10.0)
            110 -> add(SupportCardEffectType.TrainingEffect.id, ctx.participantCount * v[1].toDouble())
            111 -> add(SupportCardEffectType.TrainingEffect.id, ctx.trainedLevelSum * v[1].toDouble() / 5.0)
            113 -> if (ctx.isFriendshipTraining) add(SupportCardEffectType.TrainingEffect.id, v[2].toDouble())
            114 -> add(SupportCardEffectType.TrainingEffect.id, ctx.hpRatio * v[2].toDouble())
            115 -> add(SupportCardEffectType.InitFriendship.id, v[1].toDouble())
            116 -> add(SupportCardEffectType.TrainingEffect.id, v[1].toDouble())
            117 -> add(SupportCardEffectType.TrainingEffect.id, (ctx.trainedLevelSum / 5.0) * v[2].toDouble())
            else -> Log.d("Card", "card=${card.id} 未建模固有 type=${card.uniqueType}")
        }
        return ModifierSet(pct, emptyMap())
    }

    /** 固有 112：本次训练失败率有 v[0]% 概率归零 */
    fun zeroFailureChance(deck: List<SupportCard>, rng: Rng): Boolean {
        for (c in deck) {
            if (c.uniqueType != 112) continue
            val p = c.uniqueValues.getOrNull(0) ?: 0
            if (rng.chance(p.toDouble())) {
                Log.i("Card", "card=${c.id} 固有112 触发：失败率归零"); return true
            }
        }
        return false
    }

    fun deckModifiers(deck: List<SupportCard>, state: CharaState, ctx: ModifierContext): ModifierSet {
        var sum = ModifierSet()
        for (card in deck) {
            for ((t, v) in effectValues(card)) sum = sum.plus(ModifierSet(mapOf(t to v), emptyMap()))
            sum = sum.plus(uniqueContribution(card, state, ctx))
        }
        return sum
    }

    fun initialStats(deck: List<SupportCard>, state: CharaState): Map<GainParameterType, Int> {
        val out = LinkedHashMap<GainParameterType, Int>()
        for (card in deck) {
            for (row in card.effectRows) {
                val t = SupportCardEffectType.of(row.i("type", 0))
                val target = when (t) {
                    SupportCardEffectType.InitSpeed -> GainParameterType.Speed
                    SupportCardEffectType.InitStamina -> GainParameterType.Stamina
                    SupportCardEffectType.InitPower -> GainParameterType.Power
                    SupportCardEffectType.InitGuts -> GainParameterType.Guts
                    SupportCardEffectType.InitWiz -> GainParameterType.Wiz
                    else -> null
                } ?: continue
                out[target] = (out[target] ?: 0) + floor(valueAt(row, card.level)).toInt()
            }
        }
        return out
    }
}
