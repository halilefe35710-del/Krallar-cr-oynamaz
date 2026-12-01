package com.ajan3169.cyclesim

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Persistent live-game learner. Keeps two independent layers:
 *  - the live layer (zoneScores, pushThresholdOffset) that changes from real matches played by this app
 *  - the pro layer (proZoneBias, proPushOffset) written only by ProReplayAnalyzer
 * Effective values are the bounded sum of both layers, so pro study never overwrites live adaptation.
 */
class AdaptiveLearner private constructor(context: Context) {

    companion object {
        private const val TAG = "AdaptiveLearner"
        private const val FILE_NAME = "learning_weights.json"
        private const val MIN_ZONE = 0.4f
        private const val MAX_ZONE = 2.0f
        private const val MAX_OFFSET = 1.0f
        private const val MAX_PRO_BIAS = 0.3f
        private const val MAX_PRO_OFFSET = 0.5f
        private const val LEARN_RATE = 0.04f

        @Volatile
        private var instance: AdaptiveLearner? = null

        fun getInstance(context: Context): AdaptiveLearner {
            return instance ?: synchronized(this) {
                instance ?: AdaptiveLearner(context.applicationContext).also { instance = it }
            }
        }
    }

    private class PendingMove(val decision: PlayDecision, val startedMs: Long, val intensityBefore: Float) {
        var ticks = 0
        var capTicks = 0
        var threatTicks = 0
        var lowElixirThreat = false
        var endElixir = 0f
        var lastThreat = LaneThreat.NONE
        var lastIntensity = 0f
        var hasObservation = false
    }

    private val file = File(context.applicationContext.filesDir, FILE_NAME)
    private val zoneScores = HashMap<String, Float>()
    private val proZoneBias = HashMap<String, Float>()
    private var livePushOffset = 0f
    private var proPushOffset = 0f

    private var totalMoves = 0
    private var goodMoves = 0
    private var badMoves = 0
    private var neutralMoves = 0
    private var threatsCleared = 0
    private var threatsUnresolved = 0
    private var leaksPrevented = 0
    private var leaksSuffered = 0
    private var cleanPushes = 0
    private var poorTimings = 0
    private var pending: PendingMove? = null

    init {
        resetMaps()
        load()
    }

    private fun resetMaps() {
        zoneScores.clear()
        for (key in ZoneKeys.PLAY_ZONES) zoneScores[key] = 1.0f
    }

    @Synchronized
    fun getZoneScore(zoneKey: String): Float {
        val live = zoneScores[zoneKey] ?: 1.0f
        val pro = proZoneBias[zoneKey] ?: 0.0f
        return (live + pro).coerceIn(MIN_ZONE, MAX_ZONE)
    }

    @Synchronized
    fun getPushThresholdOffset(): Float {
        return (livePushOffset + proPushOffset).coerceIn(-MAX_OFFSET, MAX_OFFSET)
    }

    @Synchronized
    fun recordMove(decision: PlayDecision, obs: Observation) {
        if (pending != null) finalizePendingMove(obs.nowMs)
        pending = PendingMove(decision, obs.nowMs, obs.intensity)
        totalMoves++
        save()
    }

    @Synchronized
    fun observeTick(obs: Observation) {
        val p = pending ?: return
        p.ticks++
        p.hasObservation = true
        p.endElixir = obs.elixir
        p.lastThreat = obs.threat
        p.lastIntensity = obs.intensity
        if (obs.elixir >= 9.8f) p.capTicks++
        if (obs.threat != LaneThreat.NONE) {
            p.threatTicks++
            if (obs.elixir < 3.0f && obs.nowMs - p.startedMs >= 1500L) p.lowElixirThreat = true
        }
        val window = when (p.decision.state) {
            TacticalState.DEFEND, TacticalState.PREVENT_LEAK -> 6000L
            else -> 7500L
        }
        if (obs.nowMs - p.startedMs >= window) finalizePendingMove(obs.nowMs)
    }

    @Synchronized
    fun finalizePendingMove(nowMs: Long) {
        val p = pending ?: return
        pending = null
        val zone = p.decision.zoneKey
        var reward = 0.0f

        when (p.decision.state) {
            TacticalState.DEFEND -> {
                val resolved = p.hasObservation &&
                    (p.lastThreat == LaneThreat.NONE || p.lastIntensity <= p.intensityBefore * 0.5f)
                if (resolved) {
                    reward = 1.0f
                    threatsCleared++
                } else {
                    reward = -0.8f
                    threatsUnresolved++
                }
            }
            TacticalState.PREVENT_LEAK -> {
                if (p.capTicks >= 3) {
                    reward = -0.5f
                    leaksSuffered++
                } else {
                    reward = 0.5f
                    leaksPrevented++
                }
            }
            TacticalState.COUNTER_PUSH -> {
                if (p.lowElixirThreat) {
                    reward = -0.6f
                    poorTimings++
                    if (p.decision.card == CardType.HOG_RIDER) livePushOffset += 0.03f
                } else if (p.threatTicks == 0) {
                    reward = 0.8f
                    cleanPushes++
                    if (p.decision.card == CardType.HOG_RIDER && p.endElixir >= 6.0f) livePushOffset -= 0.02f
                } else {
                    reward = 0.2f
                }
            }
            TacticalState.CYCLE_TO_HOG -> {
                if (p.lowElixirThreat) {
                    reward = -0.4f
                    poorTimings++
                } else if (p.capTicks >= 3) {
                    reward = -0.3f
                    leaksSuffered++
                } else {
                    reward = 0.4f
                }
            }
            TacticalState.WAIT -> reward = 0.0f
        }

        val old = zoneScores[zone] ?: 1.0f
        zoneScores[zone] = (old + reward * LEARN_RATE).coerceIn(MIN_ZONE, MAX_ZONE)
        livePushOffset = livePushOffset.coerceIn(-MAX_OFFSET, MAX_OFFSET)

        when {
            reward > 0.25f -> goodMoves++
            reward < -0.25f -> badMoves++
            else -> neutralMoves++
        }

        AppLog.i(
            TAG,
            "Move ${p.decision.card.displayName} @ $zone [${p.decision.state}] evaluated after ${nowMs - p.startedMs}ms: reward=${fmt(reward)} zoneScore=${fmt(zoneScores[zone] ?: 1f)}"
        )
        save()
    }

    @Synchronized
    fun applyProAdjustments(zoneBias: Map<String, Float>, pushOffset: Float) {
        proZoneBias.clear()
        for ((key, value) in zoneBias) {
            if (key in ZoneKeys.PLAY_ZONES) proZoneBias[key] = value.coerceIn(-MAX_PRO_BIAS, MAX_PRO_BIAS)
        }
        proPushOffset = pushOffset.coerceIn(-MAX_PRO_OFFSET, MAX_PRO_OFFSET)
        AppLog.i(TAG, "Pro adjustments applied: pushOffset=${fmt(proPushOffset)} zones=${proZoneBias.size}")
        save()
    }

    @Synchronized
    fun clearProAdjustments() {
        proZoneBias.clear()
        proPushOffset = 0f
        save()
    }

    @Synchronized
    fun resetLearning() {
        pending = null
        resetMaps()
        livePushOffset = 0f
        totalMoves = 0
        goodMoves = 0
        badMoves = 0
        neutralMoves = 0
        threatsCleared = 0
        threatsUnresolved = 0
        leaksPrevented = 0
        leaksSuffered = 0
        cleanPushes = 0
        poorTimings = 0
        AppLog.i(TAG, "Live learning reset (pro layer kept)")
        save()
    }

    @Synchronized
    fun getSummaryText(): String {
        return "Moves $totalMoves (good $goodMoves / bad $badMoves / neutral $neutralMoves) | " +
            "push offset ${signed(livePushOffset)} live, ${signed(proPushOffset)} pro"
    }

    @Synchronized
    fun getDetailedStatsText(): String {
        val sb = StringBuilder()
        sb.append("Threats cleared: ").append(threatsCleared)
            .append(" | unresolved: ").append(threatsUnresolved).append('\n')
        sb.append("Leaks prevented: ").append(leaksPrevented)
            .append(" | suffered: ").append(leaksSuffered).append('\n')
        sb.append("Clean pushes: ").append(cleanPushes)
            .append(" | poor timings: ").append(poorTimings).append('\n')
        sb.append("Effective push offset: ").append(signed(getPushThresholdOffset())).append('\n')
        sb.append("Zone scores (live+pro):")
        for (key in ZoneKeys.PLAY_ZONES) {
            sb.append('\n').append("  ").append(key.padEnd(18)).append(fmt(getZoneScore(key)))
        }
        return sb.toString()
    }

    private fun load() {
        try {
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            readMap(root.optJSONObject("zoneScores"), zoneScores, MIN_ZONE, MAX_ZONE)
            readMap(root.optJSONObject("proZoneBias"), proZoneBias, -MAX_PRO_BIAS, MAX_PRO_BIAS)
            livePushOffset = root.optDouble("pushThresholdOffset", 0.0).toFloat().coerceIn(-MAX_OFFSET, MAX_OFFSET)
            proPushOffset = root.optDouble("proPushOffset", 0.0).toFloat().coerceIn(-MAX_PRO_OFFSET, MAX_PRO_OFFSET)
            val c = root.optJSONObject("counters")
            if (c != null) {
                totalMoves = c.optInt("totalMoves", 0)
                goodMoves = c.optInt("goodMoves", 0)
                badMoves = c.optInt("badMoves", 0)
                neutralMoves = c.optInt("neutralMoves", 0)
                threatsCleared = c.optInt("threatsCleared", 0)
                threatsUnresolved = c.optInt("threatsUnresolved", 0)
                leaksPrevented = c.optInt("leaksPrevented", 0)
                leaksSuffered = c.optInt("leaksSuffered", 0)
                cleanPushes = c.optInt("cleanPushes", 0)
                poorTimings = c.optInt("poorTimings", 0)
            }
            AppLog.i(TAG, "Loaded learning_weights.json: $totalMoves moves")
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not read learning_weights.json, using defaults", e)
            resetMaps()
            proZoneBias.clear()
            livePushOffset = 0f
            proPushOffset = 0f
        }
    }

    private fun readMap(obj: JSONObject?, target: MutableMap<String, Float>, min: Float, max: Float) {
        if (obj == null) return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key in ZoneKeys.PLAY_ZONES) {
                target[key] = obj.optDouble(key, 0.0).toFloat().coerceIn(min, max)
            }
        }
    }

    private fun mapToJson(map: Map<String, Float>): JSONObject {
        val o = JSONObject()
        for ((k, v) in map) o.put(k, v.toDouble())
        return o
    }

    private fun save() {
        try {
            val root = JSONObject()
            root.put("zoneScores", mapToJson(zoneScores))
            root.put("proZoneBias", mapToJson(proZoneBias))
            root.put("pushThresholdOffset", livePushOffset.toDouble())
            root.put("proPushOffset", proPushOffset.toDouble())
            val c = JSONObject()
            c.put("totalMoves", totalMoves)
            c.put("goodMoves", goodMoves)
            c.put("badMoves", badMoves)
            c.put("neutralMoves", neutralMoves)
            c.put("threatsCleared", threatsCleared)
            c.put("threatsUnresolved", threatsUnresolved)
            c.put("leaksPrevented", leaksPrevented)
            c.put("leaksSuffered", leaksSuffered)
            c.put("cleanPushes", cleanPushes)
            c.put("poorTimings", poorTimings)
            root.put("counters", c)
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(root.toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(2))
                tmp.delete()
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not write learning_weights.json", e)
        }
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

    private fun signed(v: Float): String = String.format(Locale.US, "%+.2f", v)
}
