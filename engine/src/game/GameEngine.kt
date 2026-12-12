package game

/** 内存驱动：按 FROM/WHERE col=? 做最小 SQL 识别，够 main() 跑通一轮 */
class FixtureDriver(private val tables: Map<String, ResultSet>) : SqlDriver {
    private val fromRe = Regex("FROM\\s+([A-Za-z0-9_]+)", RegexOption.IGNORE_CASE)
    private val whereRe = Regex("WHERE\\s+(.+?)(?:ORDER BY|$)", RegexOption.IGNORE_CASE or RegexOption.DOT_MATCHES_ALL)
    private val condRe = Regex("([A-Za-z0-9_]+)\\s*=\\s*\\?")

    override fun tableColumns(table: String): List<String> = tables[table]?.columns ?: emptyList()

    override fun query(sql: String, args: List<Any?>): ResultSet {
        val table = fromRe.find(sql)?.groupValues?.get(1) ?: return ResultSet(emptyList(), emptyList())
        val rs = tables[table] ?: return ResultSet(emptyList(), emptyList())
        val where = whereRe.find(sql)?.groupValues?.get(1) ?: return rs
        val conds = condRe.findAll(where).toList()
        var rows = rs.rows
        for ((idx, m) in conds.withIndex()) {
            val col = m.groupValues[1]
            val colIdx = rs.columns.indexOf(col)
            if (colIdx < 0) continue
            val want = args.getOrNull(idx)
            rows = rows.filter { row ->
                val have = row.getOrNull(colIdx)
                if (have is Number && want is Number) have.toLong() == want.toLong()
                else have?.toString() == want?.toString()
            }
        }
        return ResultSet(rs.columns, rows)
    }
}

class GameEngine(
    val scenarioId: Int,
    val deck: List<SupportCard>,
    master: MasterDb,
    seed: Long = 20261213L,
    val trainingLevel: Int = 1
) {
    private val repo = MasterRepository(master)
    private val cards = SupportCardSystem(repo)
    private val train = TrainingSystem(repo)
    private val turnSys = TurnSystem(repo, scenarioId)
    private val festa = FestaSystem(repo)
    private val race = RaceSystem(repo)
    private val rng = Rng(seed)

    private var state = CharaState(0, GameConstants.MAX_HP_BASE, 3, 0, 0, 0, 0, 0, 0, 0, 1, scenarioId)

    init {
        festa.init()
        Log.i("Engine", "剧本=$scenarioId 总回合=${turnSys.totalTurns} 卡组=${deck.size} seed=$seed")
    }

    fun start(): CharaState {
        val initial = cards.initialStats(deck, state)
        var s = state.copy(hp = state.maxHp, motivation = 3, turn = 1)
        for ((p, v) in initial) s = s.withStat(p, s.stat(p) + v)
        state = s
        Log.i("Engine", "开局 ${state.brief()}")
        return state
    }

    fun getState() = state

    fun doTraining(type: TrainingType): TrainingResult {
        val ctx = ModifierContext(
            trainingType = type,
            participantCount = countParticipants(type),
            cardTypeCount = deck.map { it.cardType }.distinct().size,
            isFriendshipTraining = countParticipants(type) > 0,
            hpRatio = state.hp.toDouble() / state.maxHp.toDouble(),
            trainedLevelSum = trainingLevel * deck.size)
        val mods = cards.deckModifiers(deck, state, ctx)
        var params = train.buildParams(state, type, trainingLevel, mods, 0)
        if (cards.zeroFailureChance(deck, rng)) params = params.copy(failureRate = 0.0)

        val result = train.execute(params, state, rng)
        state = train.apply(state, result)
        for (line in result.log) Log.i("Train", "T${state.turn} ${type.label} $line")

        if (scenarioId == ScenarioId.Festa.id) {
            val a = festa.actOf(type)
            if (a != null && a.state != ActTrainingState.Unavailable) {
                festa.onActTraining(type, result.success).forEach { Log.i("Festa", it) }
            } else {
                festa.gainGauge(type).forEach { Log.i("Festa", it) }
            }
        }
        for (c in deck) if (c.bestTraining() == type) c.friendship = (c.friendship + 7).coerceAtMost(100)
        return result
    }

    private fun countParticipants(type: TrainingType) =
        deck.count { it.bestTraining() == type }.coerceAtMost(5)

    fun advanceTurn(): TurnEvent {
        val event = turnSys.advance(state, rng)
        var s = state.copy(turn = event.turn,
            motivation = (state.motivation + event.motivationDelta).coerceIn(1, 5))
        val msgs = ArrayList<String>(event.messages)
        if (event.kind == TurnKind.Finished) { state = s; return event }
        if (scenarioId == ScenarioId.Festa.id) {
            if (event.kind == TurnKind.Fusion) msgs.addAll(festa.fuse(event.turn))
            if (event.kind == TurnKind.Checkpoint) {
                festa.checkpoint(event.turn)?.let { msgs.addAll(it.messages) }
            }
            Log.i("Festa", festa.snapshot())
        }
        state = s
        return event.copy(messages = msgs)
    }

    fun runRace(programId: Int): RaceResult {
        val mods = cards.deckModifiers(deck, state, ModifierContext())
        val res = race.simulate(state, programId, mods, festa.checkPointRaceBonus, rng)
        state = race.apply(state, res)
        return res
    }

    /** 完整跑一轮：78 回合，体力不足就休息 */
    fun runFullRun(): List<String> {
        val trace = ArrayList<String>()
        trace.add("== start == " + start().brief())
        while (state.turn < turnSys.totalTurns) {
            val ev = advanceTurn()
            if (ev.turn > turnSys.totalTurns || ev.kind == TurnKind.Finished) break
            for (m in ev.messages) trace.add("T${ev.turn} ${ev.phase} [$m]")

            if (ev.kind == TurnKind.Race) {
                val r = runRace(1001)
                trace.add("T${ev.turn} 比赛 第${r.rank}名 粉丝+${r.fansGained}")
            } else if (state.hp < 25) {
                val (s2, msgs) = turnSys.rest(state)
                state = s2
                msgs.forEach { trace.add("T${ev.turn} $it") }
            } else {
                val type = pickTraining()
                val r = doTraining(type)
                trace.add("T${ev.turn} 训练 ${type.label} ${if (r.success) "成功" else "失败"} 收益=${r.gain} 体力${r.hpDelta}")
            }
            if (ev.turn % 12 == 0) trace.add("T${ev.turn} 状态 ${state.brief()}")
        }
        trace.add("== 结束 == " + state.brief() + " 评分约=" + estimateScore())
        return trace
    }

    private fun pickTraining(): TrainingType {
        if (state.hp < 45) return TrainingType.Study
        return if (rng.chance(60.0)) TrainingType.Turf else TrainingType.Study
    }

    fun estimateScore() = state.speed + state.stamina + state.power + state.guts + state.wiz + state.skillPoint * 2
}

// ==================== Fixture：无 DB 也能跑通一轮 ====================
fun fixtureDb(): MasterDb {
    fun rs(cols: List<String>, rows: List<List<Any?>>) = ResultSet(cols, rows)

    val trainingCols = listOf("id", "command_id", "command_level", "command_type", "failure_rate")
    val trainingRows = ArrayList<List<Any?>>()
    var id = 1
    val fails = mapOf(
        101 to intArrayOf(520, 524, 528, 532, 536),
        102 to intArrayOf(516, 520, 524, 528, 532),
        103 to intArrayOf(532, 536, 540, 544, 548),
        105 to intArrayOf(507, 511, 515, 519, 523),
        106 to intArrayOf(320, 321, 322, 323, 324))
    for ((cmd, arr) in fails) for (lv in 1..5) trainingRows.add(listOf(id++, cmd, lv, 1, arr[lv - 1]))

    val effectCols = listOf("id", "command_id", "sub_id", "result_state", "target_type", "effect_value", "scenario_id")
    val tmp = ArrayList<List<Any?>>()
    fun eff(cmd: Int, st: Int, t: Int, v: Int) = tmp.add(listOf(cmd, 1, st, t, v, 1))
    eff(101, 2, 1, 11); eff(101, 2, 3, 6); eff(101, 2, 30, 4); eff(101, 2, 10, -21)
    eff(102, 2, 2, 6); eff(102, 2, 3, 9); eff(102, 2, 30, 4); eff(102, 2, 10, -20)
    eff(103, 2, 1, 5); eff(103, 2, 3, 5); eff(103, 2, 4, 8); eff(103, 2, 30, 4); eff(103, 2, 10, -22)
    eff(105, 2, 2, 10); eff(105, 2, 4, 6); eff(105, 2, 30, 4); eff(105, 2, 10, -19)
    eff(106, 1, 10, 5); eff(106, 2, 1, 2); eff(106, 2, 5, 10); eff(106, 2, 30, 5); eff(106, 2, 10, 5)
    eff(701, 2, 10, 50)
    val effectRows = tmp.mapIndexed { i, r -> listOf<Any?>(i + 1) + r }

    val tables = HashMap<String, ResultSet>()
    tables["single_mode_training"] = rs(trainingCols, trainingRows)
    tables["single_mode_training_effect"] = rs(effectCols, effectRows)
    tables["race_motivation_rate"] = rs(listOf("id", "motivation_rate"),
        listOf(listOf(1, 9600), listOf(2, 9800), listOf(3, 10000), listOf(4, 10200), listOf(5, 10400)))
    tables["single_mode_15_schedule"] = rs(listOf("id", "turn_num", "need_act_num", "need_act_level"),
        listOf(listOf(1, 24, 5, 3), listOf(2, 48, 5, 5), listOf(3, 68, 5, 6)))
    tables["single_mode_15_act_info"] = rs(listOf("act_type", "command_id"),
        (1..5).map { listOf<Any?>(it, 5100 + it) })
    return MasterDb(FixtureDriver(tables))
}

fun demoCard(id: Int, cmd: Int, rows: List<Map<String, Any?>>, uType: Int, uVals: List<Int>): SupportCard {
    fun eff(t: Int, init: Int, lv50: Int): Map<String, Any?> = linkedMapOf(
        "type" to t, "init" to init, "limit_lv5" to -1, "limit_lv10" to -1, "limit_lv15" to -1,
        "limit_lv20" to -1, "limit_lv25" to -1, "limit_lv30" to -1, "limit_lv35" to -1,
        "limit_lv40" to -1, "limit_lv45" to -1, "limit_lv50" to lv50)
    return SupportCard(id, id / 10, 3, 50, 4, 1, cmd, rows, emptyList(), uType, uVals)
}

fun main() {
    Log.enabled = true
    Log.minLevel = 2
    val deck = listOf(
        demoCard(30006, 101, listOf(
            linkedMapOf("type" to 8, "init" to 10, "limit_lv50" to 20),
            linkedMapOf("type" to 30, "init" to 1, "limit_lv50" to 1),
            linkedMapOf("type" to 19, "init" to 5, "limit_lv50" to 65)), 101, listOf(80, 3, 2, 0, 0)),
        demoCard(30007, 105, listOf(
            linkedMapOf("type" to 8, "init" to 10, "limit_lv50" to 20),
            linkedMapOf("type" to 27, "init" to 0, "limit_lv50" to 5),
            linkedMapOf("type" to 28, "init" to 0, "limit_lv50" to 10)), 1, listOf(10, 0, 0, 0, 0)))
    val engine = GameEngine(15, deck, fixtureDb(), 20261213L)
    val trace = engine.runFullRun()
    println("------ 完整一轮（78 回合）------")
    trace.forEach { println(it) }
}
