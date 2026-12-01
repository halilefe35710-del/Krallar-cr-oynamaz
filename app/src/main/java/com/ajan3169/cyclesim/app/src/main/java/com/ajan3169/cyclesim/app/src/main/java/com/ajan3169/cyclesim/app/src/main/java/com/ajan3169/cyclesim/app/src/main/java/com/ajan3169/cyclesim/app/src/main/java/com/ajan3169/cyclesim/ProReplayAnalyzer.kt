package com.ajan3169.cyclesim

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class ProMatchEvent(
    val sec: Float,
    val card: CardType,
    val zoneKey: String,
    val elixirBefore: Float,
    val threat: LaneThreat
)

data class ProMatchReplay(
    val id: String,
    val outcome: MatchOutcome,
    val events: List<ProMatchEvent>
)

data class ParseResult(val matches: List<ProMatchReplay>, val errors: List<String>)

data class ProInsights(
    val matches: Int,
    val wins: Int,
    val losses: Int,
    val draws: Int,
    val totalPlays: Int,
    val hogLaunches: Int,
    val avgHogLaunchElixir: Float,
    val cheapCyclesPerMinute: Float,
    val cheapCycleShare: Float,
    val centerByThreat: Map<LaneThreat, Int>,
    val backlineByThreat: Map<LaneThreat, Int>,
    val bestZones: List<String>,
    val worstZones: List<String>,
    val pushOffset: Float,
    val zoneBias: Map<String, Float>
)

/**
 * Separate study module: learns habits from recorded 2.6 Hog Cycle matches and writes bounded
 * adjustments into the pro layer of AdaptiveLearner (live adaptation is never overwritten).
 */
class ProReplayAnalyzer private constructor(context: Context) {

    companion object {
        private const val TAG = "ProReplay"
        private const val FILE_NAME = "pro_match_insights.json"
        private const val NEUTRAL_HOG_ELIXIR = 6.6f

        @Volatile
        private var instance: ProReplayAnalyzer? = null

        fun getInstance(context: Context): ProReplayAnalyzer {
            return instance ?: synchronized(this) {
                instance ?: ProReplayAnalyzer(context.applicationContext).also { instance = it }
            }
        }

        val SAMPLE_TEXT: String = """
# Built-in sample 2.6 Hog Cycle matches. Format: sec,card,zone,elixirBefore,threat
MATCH id=pro-sample-01 outcome=WIN
3,Ice Spirit,mid_defense,9.7,NONE
8,Hog Rider,hog_left,7.2,NONE
10,Ice Spirit,hog_left,3.6,NONE
18,Skeletons,mid_defense,7.1,NONE
24,Cannon,center_pull_right,6.8,RIGHT
31,Ice Golem,center_pull_right,5.4,RIGHT
38,Hog Rider,hog_right,7.6,NONE
46,The Log,spell_left,6.2,LEFT
57,Musketeer,backline_right,8.4,LEFT
66,Skeletons,mid_defense,9.4,NONE
72,Hog Rider,hog_left,6.9,NONE
84,Ice Golem,center_pull_left,6.0,LEFT
97,Fireball,spell_right,7.7,RIGHT
112,Hog Rider,hog_right,7.4,NONE
128,Ice Spirit,mid_defense,9.5,NONE

MATCH id=pro-sample-02 outcome=WIN
5,Skeletons,mid_defense,9.9,NONE
11,Hog Rider,hog_right,6.8,NONE
14,Ice Spirit,hog_right,3.1,NONE
22,Ice Golem,center_pull_left,6.5,LEFT
29,Cannon,center_pull_left,6.9,LEFT
40,Hog Rider,hog_left,7.1,NONE
49,Musketeer,backline_left,8.9,RIGHT
58,The Log,spell_right,5.9,RIGHT
70,Ice Spirit,mid_defense,9.3,NONE
79,Hog Rider,hog_right,7.0,NONE
93,Skeletons,mid_defense,6.4,BOTH
105,Ice Golem,center_pull_right,7.2,BOTH
121,Fireball,spell_left,8.1,LEFT
150,Hog Rider,hog_left,7.3,NONE

MATCH id=pro-sample-03 outcome=LOSS
4,Ice Spirit,mid_defense,9.6,NONE
9,Hog Rider,hog_left,6.2,NONE
13,Skeletons,mid_defense,3.0,NONE
20,Musketeer,backline_left,7.9,NONE
27,Hog Rider,hog_left,5.8,NONE
33,Fireball,spell_left,6.6,LEFT
41,Cannon,center_pull_right,4.9,RIGHT
52,Hog Rider,hog_right,6.5,NONE
60,Ice Golem,center_pull_left,5.1,BOTH
75,The Log,spell_left,4.2,LEFT
92,Hog Rider,hog_left,6.0,NONE
110,Musketeer,backline_right,6.8,RIGHT
131,Skeletons,mid_defense,3.5,LEFT
"""

        /** Parses "MATCH id=x outcome=WIN" headers followed by "sec,card,zone,elixir,threat" lines. */
        fun parseMatches(text: String): ParseResult {
            val matches = ArrayList<ProMatchReplay>()
            val errors = ArrayList<String>()
            var currentId: String? = null
            var currentOutcome = MatchOutcome.DRAW
            var events = ArrayList<ProMatchEvent>()
            var open = false

            fun flush() {
                if (open && events.isNotEmpty()) {
                    val hash = Integer.toHexString(events.hashCode() * 31 + currentOutcome.ordinal)
                    val id = currentId ?: ("custom-$hash")
                    matches.add(ProMatchReplay(id, currentOutcome, events.toList()))
                }
                events = ArrayList()
                currentId = null
                currentOutcome = MatchOutcome.DRAW
                open = false
            }

            val lines = text.lines()
            for ((index, raw) in lines.withIndex()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val lineNo = index + 1
                if (line.uppercase(Locale.US).startsWith("MATCH")) {
                    flush()
                    open = true
                    for (token in line.split(Regex("\\s+")).drop(1)) {
                        val upper = token.uppercase(Locale.US)
                        if (upper.startsWith("ID=")) {
                            currentId = token.substring(3)
                        } else {
                            val value = if (upper.startsWith("OUTCOME=")) upper.substring(8) else upper
                            val outcome = MatchOutcome.values().firstOrNull { it.name == value }
                            if (outcome != null) currentOutcome = outcome
                        }
                    }
                    continue
                }
                val parts = line.split(',').map { it.trim() }
                if (parts.size != 5) {
                    errors.add("Line $lineNo: expected sec,card,zone,elixir,threat")
                    continue
                }
                val sec = parts[0].toFloatOrNull()
                val card = CardType.fromName(parts[1])
                val zone = parts[2].lowercase(Locale.US)
                val elixir = parts[3].toFloatOrNull()
                val threat = LaneThreat.values().firstOrNull { it.name == parts[4].uppercase(Locale.US) }
                if (sec == null || card == null || elixir == null || threat == null || zone !in ZoneKeys.PLAY_ZONES) {
                    errors.add("Line $lineNo: invalid value in \"$line\"")
                    continue
                }
                open = true
                events.add(ProMatchEvent(sec.coerceAtLeast(0f), card, zone, elixir.coerceIn(0f, 10f), threat))
            }
            flush()
            return ParseResult(matches, errors)
        }
    }

    private class Aggregate {
        var matches = 0
        var wins = 0
        var losses = 0
        var draws = 0
        var totalPlays = 0
        var hogLaunches = 0
        var hogElixirSum = 0.0
        var cheapPlays = 0
        var totalSec = 0.0
        val center = IntArray(3)
        val back = IntArray(3)
        val zoneWin = HashMap<String, Int>()
        val zoneLoss = HashMap<String, Int>()
        val zoneTotal = HashMap<String, Int>()
        val ids = LinkedHashSet<String>()

        private fun threatIndex(t: LaneThreat): Int = when (t) {
            LaneThreat.LEFT -> 0
            LaneThreat.RIGHT -> 1
            LaneThreat.BOTH -> 2
            LaneThreat.NONE -> -1
        }

        fun add(replay: ProMatchReplay) {
            ids.add(replay.id)
            matches++
            when (replay.outcome) {
                MatchOutcome.WIN -> wins++
                MatchOutcome.LOSS -> losses++
                MatchOutcome.DRAW -> draws++
            }
            val maxSec = replay.events.maxOfOrNull { it.sec } ?: 0f
            totalSec += maxOf(60.0, maxSec.toDouble())
            for (e in replay.events) {
                totalPlays++
                zoneTotal[e.zoneKey] = (zoneTotal[e.zoneKey] ?: 0) + 1
                if (replay.outcome == MatchOutcome.WIN) zoneWin[e.zoneKey] = (zoneWin[e.zoneKey] ?: 0) + 1
                if (replay.outcome == MatchOutcome.LOSS) zoneLoss[e.zoneKey] = (zoneLoss[e.zoneKey] ?: 0) + 1
                if (e.card == CardType.HOG_RIDER) {
                    hogLaunches++
                    hogElixirSum += e.elixirBefore.toDouble()
                }
                if (e.card.isCheapCycle) cheapPlays++
                val idx = threatIndex(e.threat)
                if (idx >= 0) {
                    if (e.card == CardType.CANNON || e.card == CardType.ICE_GOLEM || e.zoneKey.startsWith("center_pull")) {
                        center[idx]++
                    } else if (e.card == CardType.MUSKETEER || e.zoneKey.startsWith("backline")) {
                        back[idx]++
                    }
                }
            }
        }
    }

    private val file = File(context.applicationContext.filesDir, FILE_NAME)
    private val learner = AdaptiveLearner.getInstance(context.applicationContext)
    private var aggregate = Aggregate()
    private var lastInsights: ProInsights? = null

    init {
        loadAggregate()
        if (aggregate.matches > 0) lastInsights = computeInsights(aggregate)
    }

    @Synchronized
    fun analyzeMatch(replay: ProMatchReplay): ProInsights {
        val temp = Aggregate()
        temp.add(replay)
        return computeInsights(temp)
    }

    @Synchronized
    fun analyzeMatches(replays: List<ProMatchReplay>): ProInsights {
        var added = 0
        for (r in replays) {
            if (aggregate.ids.contains(r.id)) {
                AppLog.i(TAG, "Match ${r.id} already analyzed (use Reset pro study to re-import)")
                continue
            }
            aggregate.add(r)
            added++
        }
        val insights = computeInsights(aggregate)
        lastInsights = insights
        persist(insights)
        learner.applyProAdjustments(insights.zoneBias, insights.pushOffset)
        AppLog.i(TAG, "Analyzed $added new match(es). Total ${aggregate.matches}. Push offset ${"%+.2f".format(Locale.US, insights.pushOffset)}")
        return insights
    }

    fun analyzeSample(): ProInsights {
        val parsed = parseMatches(SAMPLE_TEXT)
        return analyzeMatches(parsed.matches)
    }

    @Synchronized
    fun reset() {
        aggregate = Aggregate()
        lastInsights = null
        try {
            if (file.exists() && !file.delete()) AppLog.w(TAG, "Could not delete pro_match_insights.json")
        } catch (e: SecurityException) {
            AppLog.e(TAG, "Could not delete pro_match_insights.json", e)
        }
        learner.clearProAdjustments()
        AppLog.i(TAG, "Pro study reset (live learning untouched)")
    }

    @Synchronized
    fun getProInsightsSummary(): String {
        val ins = lastInsights
        if (ins == null || ins.matches == 0) {
            return "No pro matches analyzed yet. Tap \"Analyze Pro 2.6 Match\" for the built-in samples or paste your own."
        }
        val sb = StringBuilder()
        sb.append("Matches ${ins.matches} (W ${ins.wins} / L ${ins.losses} / D ${ins.draws}), plays ${ins.totalPlays}\n")
        sb.append("Avg elixir at Hog launch: ${f1(ins.avgHogLaunchElixir)} (${ins.hogLaunches} launches)\n")
        sb.append("Cheap cycles: ${f1(ins.cheapCyclesPerMinute)}/min, ${(ins.cheapCycleShare * 100).toInt()}% of plays\n")
        sb.append("Under threat, center pull L/R/B: ${threatTriple(ins.centerByThreat)}\n")
        sb.append("Under threat, backline DPS L/R/B: ${threatTriple(ins.backlineByThreat)}\n")
        sb.append("Favoured zones: ${ins.bestZones.joinToString(", ")}\n")
        sb.append("Less favoured: ${ins.worstZones.joinToString(", ")}\n")
        sb.append("Applied push offset: ${"%+.2f".format(Locale.US, ins.pushOffset)}")
        return sb.toString()
    }

    private fun threatTriple(map: Map<LaneThreat, Int>): String {
        return "${map[LaneThreat.LEFT] ?: 0}/${map[LaneThreat.RIGHT] ?: 0}/${map[LaneThreat.BOTH] ?: 0}"
    }

    private fun f1(v: Float): String = String.format(Locale.US, "%.1f", v)

    private fun computeInsights(a: Aggregate): ProInsights {
        val avg = if (a.hogLaunches > 0) (a.hogElixirSum / a.hogLaunches).toFloat() else NEUTRAL_HOG_ELIXIR
        val minutes = (a.totalSec / 60.0).coerceAtLeast(0.5)
        val cheapPerMinute = (a.cheapPlays / minutes).toFloat()
        val share = if (a.totalPlays > 0) a.cheapPlays.toFloat() / a.totalPlays else 0f
        val pushOffset = if (a.hogLaunches > 0) ((avg - NEUTRAL_HOG_ELIXIR) * 0.4f).coerceIn(-0.5f, 0.5f) else 0f

        val centerTotal = a.center.sum()
        val backTotal = a.back.sum()
        val centerShare = if (centerTotal + backTotal > 0) centerTotal.toFloat() / (centerTotal + backTotal) else 0.5f

        val bias = LinkedHashMap<String, Float>()
        for (zone in ZoneKeys.PLAY_ZONES) {
            val win = a.zoneWin[zone] ?: 0
            val loss = a.zoneLoss[zone] ?: 0
            val total = a.zoneTotal[zone] ?: 0
            var b = 0f
            if (a.totalPlays > 0) {
                b += (win - loss).toFloat() / (win + loss + 2) * 0.4f
                b += (total.toFloat() / a.totalPlays - 1f / ZoneKeys.PLAY_ZONES.size) * 0.5f
            }
            if (centerTotal + backTotal > 0) {
                if (zone.startsWith("center_pull") && centerShare > 0.55f) b += 0.05f
                if (zone.startsWith("backline") && centerShare < 0.45f) b += 0.05f
            }
            bias[zone] = b.coerceIn(-0.3f, 0.3f)
        }
        val sorted = bias.entries.sortedByDescending { it.value }
        val centerMap = mapOf(
            LaneThreat.LEFT to a.center[0], LaneThreat.RIGHT to a.center[1], LaneThreat.BOTH to a.center[2]
        )
        val backMap = mapOf(
            LaneThreat.LEFT to a.back[0], LaneThreat.RIGHT to a.back[1], LaneThreat.BOTH to a.back[2]
        )
        return ProInsights(
            matches = a.matches,
            wins = a.wins,
            losses = a.losses,
            draws = a.draws,
            totalPlays = a.totalPlays,
            hogLaunches = a.hogLaunches,
            avgHogLaunchElixir = avg,
            cheapCyclesPerMinute = cheapPerMinute,
            cheapCycleShare = share,
            centerByThreat = centerMap,
            backlineByThreat = backMap,
            bestZones = sorted.take(3).map { it.key },
            worstZones = sorted.takeLast(2).map { it.key },
            pushOffset = pushOffset,
            zoneBias = bias
        )
    }

    private fun intMapToJson(map: Map<String, Int>): JSONObject {
        val o = JSONObject()
        for ((k, v) in map) o.put(k, v)
        return o
    }

    private fun readIntMap(o: JSONObject?, target: MutableMap<String, Int>) {
        if (o == null) return
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            target[k] = o.optInt(k, 0)
        }
    }

    private fun persist(insights: ProInsights) {
        try {
            val a = aggregate
            val agg = JSONObject()
            agg.put("matches", a.matches)
            agg.put("wins", a.wins)
            agg.put("losses", a.losses)
            agg.put("draws", a.draws)
            agg.put("totalPlays", a.totalPlays)
            agg.put("hogLaunches", a.hogLaunches)
            agg.put("hogElixirSum", a.hogElixirSum)
            agg.put("cheapPlays", a.cheapPlays)
            agg.put("totalSec", a.totalSec)
            agg.put("center", JSONArray(a.center.toList()))
            agg.put("back", JSONArray(a.back.toList()))
            agg.put("zoneWin", intMapToJson(a.zoneWin))
            agg.put("zoneLoss", intMapToJson(a.zoneLoss))
            agg.put("zoneTotal", intMapToJson(a.zoneTotal))
            agg.put("ids", JSONArray(a.ids.toList()))

            val ins = JSONObject()
            ins.put("avgHogLaunchElixir", insights.avgHogLaunchElixir.toDouble())
            ins.put("cheapCyclesPerMinute", insights.cheapCyclesPerMinute.toDouble())
            ins.put("cheapCycleShare", insights.cheapCycleShare.toDouble())
            ins.put("pushOffset", insights.pushOffset.toDouble())
            val bias = JSONObject()
            for ((k, v) in insights.zoneBias) bias.put(k, v.toDouble())
            ins.put("zoneBias", bias)
            ins.put("bestZones", JSONArray(insights.bestZones))

            val root = JSONObject()
            root.put("aggregate", agg)
            root.put("insights", ins)
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(root.toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(2))
                tmp.delete()
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not write pro_match_insights.json", e)
        }
    }

    private fun loadAggregate() {
        try {
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            val o = root.optJSONObject("aggregate") ?: return
            val a = Aggregate()
            a.matches = o.optInt("matches", 0)
            a.wins = o.optInt("wins", 0)
            a.losses = o.optInt("losses", 0)
            a.draws = o.optInt("draws", 0)
            a.totalPlays = o.optInt("totalPlays", 0)
            a.hogLaunches = o.optInt("hogLaunches", 0)
            a.hogElixirSum = o.optDouble("hogElixirSum", 0.0)
            a.cheapPlays = o.optInt("cheapPlays", 0)
            a.totalSec = o.optDouble("totalSec", 0.0)
            val c = o.optJSONArray("center")
            val b = o.optJSONArray("back")
            for (i in 0 until 3) {
                a.center[i] = c?.optInt(i, 0) ?: 0
                a.back[i] = b?.optInt(i, 0) ?: 0
            }
            readIntMap(o.optJSONObject("zoneWin"), a.zoneWin)
            readIntMap(o.optJSONObject("zoneLoss"), a.zoneLoss)
            readIntMap(o.optJSONObject("zoneTotal"), a.zoneTotal)
            val ids = o.optJSONArray("ids")
            if (ids != null) {
                for (i in 0 until ids.length()) a.ids.add(ids.optString(i))
            }
            aggregate = a
            AppLog.i(TAG, "Loaded pro_match_insights.json: ${a.matches} matches")
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not read pro_match_insights.json, starting clean", e)
            aggregate = Aggregate()
        }
    }
}
