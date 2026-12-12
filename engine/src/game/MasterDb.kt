package game

data class ResultSet(val columns: List<String>, val rows: List<List<Any?>>)

/** SQLite 驱动抽象：Android 用 SQLiteDatabase 实现，测试用内存实现 */
interface SqlDriver {
    fun query(sql: String, args: List<Any?>): ResultSet
    fun tableColumns(table: String): List<String>
    fun close() {}
}

class MasterDb(private val driver: SqlDriver) {
    private val colCache = HashMap<String, List<String>>()

    fun tableColumns(table: String): List<String> {
        colCache[table]?.let { return it }
        val fetched = runCatching { driver.tableColumns(table) }.getOrDefault(emptyList())
        colCache[table] = fetched
        return fetched
    }

    fun hasTable(table: String) = tableColumns(table).isNotEmpty()

    fun query(sql: String, vararg args: Any?): List<Map<String, Any?>> {
        val rs = runCatching { driver.query(sql, args.toList()) }.getOrElse {
            Log.w("MasterDb", "查询失败 $sql -> ${it.message}")
            return emptyList()
        }
        val out = ArrayList<Map<String, Any?>>(rs.rows.size)
        for (r in rs.rows) {
            val m = LinkedHashMap<String, Any?>(rs.columns.size)
            for (idx in rs.columns.indices) m[rs.columns[idx]] = if (idx < r.size) r[idx] else null
            out.add(m)
        }
        return out
    }

    fun queryOn(table: String, where: String = "", orderBy: String = "", vararg args: Any?): List<Map<String, Any?>> {
        if (!hasTable(table)) {
            Log.w("MasterDb", "缺少表 $table")
            return emptyList()
        }
        val sb = StringBuilder("SELECT * FROM ").append(table)
        if (where.isNotBlank()) sb.append(" WHERE ").append(where)
        if (orderBy.isNotBlank()) sb.append(" ORDER BY ").append(orderBy)
        return query(sb.toString(), *args)
    }

    fun close() = driver.close()
}

/** master.mdb 类型化访问层：所有数值从这里出 */
class MasterRepository(val db: MasterDb) {
    private val memo = HashMap<String, Any?>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> cached(key: String, block: () -> T): T {
        if (memo.containsKey(key)) return memo[key] as T
        val v = block(); memo[key] = v; return v
    }

    /** single_mode_training.failure_rate 是万分比：520 = 5.20% */
    fun trainingFailureRaw(commandId: Int, level: Int): Int = cached("fr:$commandId:$level") {
        val exact = db.queryOn("single_mode_training", "command_id = ? AND command_level = ?", "", commandId, level)
        if (exact.isNotEmpty()) return@cached exact[0].i("failure_rate")
        val anyLv = db.queryOn("single_mode_training", "command_id = ?", "command_level", commandId)
        if (anyLv.isNotEmpty()) anyLv[0].i("failure_rate") else 0
    }

    fun trainingMaxLevel(commandId: Int): Int = cached("ml:$commandId") {
        val rows = db.queryOn("single_mode_training", "command_id = ?", "command_level DESC", commandId)
        if (rows.isEmpty()) 1 else rows[0].i("command_level", 1)
    }

    fun trainingRow(commandId: Int, level: Int): Map<String, Any?>? =
        db.queryOn("single_mode_training", "command_id = ? AND command_level = ?", "", commandId, level).firstOrNull()

    /** sub_id 恒为 1（303 外出才用 2/3） */
    fun trainingEffects(commandId: Int, scenarioId: Int, resultState: Int): List<Pair<GainParameterType, Int>> =
        cached("te:$commandId:$scenarioId:$resultState") {
            val rows = db.queryOn(
                "single_mode_training_effect",
                "command_id = ? AND scenario_id = ? AND result_state = ?",
                "sub_id", commandId, scenarioId, resultState
            )
            val picked = if (rows.any { it.i("sub_id", 1) == 1 }) rows.filter { it.i("sub_id", 1) == 1 } else rows
            picked.mapNotNull { r ->
                val t = GainParameterType.of(r.i("target_type", -1)) ?: return@mapNotNull null
                t to r.i("effect_value")
            }
        }

    fun scenarioTotalTurn(scenarioId: Int): Int = cached("turn:$scenarioId") {
        val rows = db.queryOn("single_mode_scenario", "id = ?", "", scenarioId)
        if (rows.isNotEmpty()) {
            val r = rows[0]
            for (k in listOf("total_turn", "turn_num", "max_turn", "total_turn_num")) {
                if (r.containsKey(k) && r.i(k) > 0) return@cached r.i(k)
            }
        }
        GameConstants.TURN_BY_SCENARIO[scenarioId] ?: GameConstants.TOTAL_TURN_DEFAULT
    }

    /** race_motivation_rate 存 9600~10400（×10000 定点） */
    fun motivationCoef(motivation: Int): Double = cached("mood:$motivation") {
        val rows = db.queryOn("race_motivation_rate", "", "id")
        for (r in rows) {
            val id = if (r.containsKey("motivation")) r.i("motivation") else r.i("id")
            if (id == motivation) {
                val raw = r.d("motivation_rate", 0.0)
                if (raw > 0.0) return@cached raw / 10000.0
            }
        }
        GameConstants.MOTIVATION_FALLBACK[motivation] ?: 1.0
    }

    fun program(programId: Int): Map<String, Any?>? =
        db.queryOn("single_mode_program", "id = ?", "", programId).firstOrNull()

    fun rewardRows(rewardSetId: Int): List<Map<String, Any?>> =
        db.queryOn("single_mode_reward_set", "reward_set_id = ?", "order_min", rewardSetId)

    fun fanRows(fanSetId: Int): List<Map<String, Any?>> =
        db.queryOn("single_mode_fan_count", "fan_set_id = ?", "order", fanSetId)

    fun supportCard(cardId: Int): Map<String, Any?>? =
        db.queryOn("support_card_data", "id = ?", "", cardId).firstOrNull()

    fun supportCardEffects(effectTableId: Int): List<Map<String, Any?>> =
        cached("sce:$effectTableId") { db.queryOn("support_card_effect_table", "id = ?", "type", effectTableId) }

    fun supportCardUnique(uniqueEffectId: Int): List<Map<String, Any?>> =
        cached("scu:$uniqueEffectId") { db.queryOn("support_card_unique_effect", "id = ?", "lv", uniqueEffectId) }

    fun supportCardMaxLevel(rarity: Int, limitBreak: Int): Int = cached("scl:$rarity:$limitBreak") {
        val rows = db.queryOn("support_card_limit", "rarity = ?", "", rarity)
        if (rows.isNotEmpty()) {
            val col = "limit_" + limitBreak.coerceIn(0, 4)
            if (rows[0].containsKey(col)) return@cached rows[0].i(col, 30)
        }
        val base = when (rarity) { 1 -> 20; 2 -> 25; else -> 30 }
        base + limitBreak.coerceIn(0, 4) * 5
    }

    fun festaSchedule() = db.queryOn("single_mode_15_schedule", "", "turn_num")
    fun festaActInfo() = db.queryOn("single_mode_15_act_info", "", "act_type")
    fun festaActEffects() = db.queryOn("single_mode_15_act_effect", "", "level")
    fun festaAdvices() = db.queryOn("single_mode_15_advice", "", "id")
    fun festaAdviceEffects(adviceId: Int) = cached("fae:$adviceId") {
        db.queryOn("single_mode_15_advice_effect", "advice_id = ?", "level", adviceId)
    }
    fun festaFusionEffects() = db.queryOn("single_mode_15_fusion_effect", "", "advice_id")
    fun festaFusionEffects(adviceId: Int) = cached("ffe:$adviceId") {
        db.queryOn("single_mode_15_fusion_effect", "advice_id = ?", "effect_type", adviceId)
    }
    fun festaCheckPointEffects(scheduleId: Int, resultState: Int) = cached("fcp:$scheduleId:$resultState") {
        db.queryOn("single_mode_15_check_point_effect",
            "schedule_id = ? AND result_state = ?", "effect_type", scheduleId, resultState)
    }
    fun festaFinalsEffects() = db.queryOn("single_mode_15_finals_act_effect", "", "effect_type")
    fun festaAdviceRecommendTurns() =
        db.queryOn("single_mode_15_advice_recommend", "", "turn_num").map { it.i("turn_num") }

    fun eventChoiceRewards() = db.queryOn("single_mode_event_choice_reward", "", "id")
    fun restEffects(scenarioId: Int) =
        trainingEffects(TrainingCommandId.Rest.id, scenarioId, TrainingResultType.Success.state)
}
