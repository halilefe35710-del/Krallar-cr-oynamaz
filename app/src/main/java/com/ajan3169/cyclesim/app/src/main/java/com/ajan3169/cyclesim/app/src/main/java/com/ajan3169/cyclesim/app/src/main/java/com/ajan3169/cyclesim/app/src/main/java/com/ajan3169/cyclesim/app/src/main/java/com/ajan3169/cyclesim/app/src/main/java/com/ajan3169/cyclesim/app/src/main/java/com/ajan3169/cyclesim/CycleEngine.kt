package com.ajan3169.cyclesim

import java.util.Locale

/**
 * Tactical brain for the exact 2.6 Hog Cycle deck.
 * Tracks the 4-card hand and the 4-card queue the way Clash Royale rotates them:
 * a played card goes to the back of the queue and the front queue card takes its slot.
 */
class CycleEngine(private val learner: AdaptiveLearner) {

    companion object {
        const val HAND_SIZE = 4
        const val DOUBLE_ELIXIR_SEC = 180f
        private const val CAP_SINGLE = 9.3f
        private const val CAP_DOUBLE = 8.9f
        private const val PUSH_BASE_SINGLE = 6.0f
        private const val PUSH_BASE_DOUBLE = 5.0f
        private const val HEALTHY_SINGLE = 7.2f
        private const val HEALTHY_DOUBLE = 5.8f
        private const val AFFORD_MARGIN = 0.2f
        private const val SUPPORT_WINDOW_MS = 2600L
        private const val COMBO_WINDOW_MS = 7000L
        private val CHEAP_PRIORITY = listOf(
            CardType.SKELETONS,
            CardType.ICE_SPIRIT,
            CardType.ICE_GOLEM,
            CardType.THE_LOG
        )
    }

    private class Candidate(val card: CardType, val zone: String, val score: Float, val why: String)

    private val hand = ArrayList<CardType>()
    private val queue = ArrayList<CardType>()
    private var lastDefendAtMs = -100000L
    private var lastHogAtMs = -100000L
    private var lastHogSide: String? = null
    private var supportPending = false
    private var lastBackSide: String? = null
    private var lastBackAtMs = -100000L

    @Volatile
    var lastState: TacticalState = TacticalState.WAIT
        private set

    @Volatile
    var lastReason: String = "idle"
        private set

    init {
        reset(BotSettings.DEFAULT_ORDER)
    }

    @Synchronized
    fun reset(order: List<CardType>) {
        val valid = if (order.size == 8 && order.toSet().size == 8) order else BotSettings.DEFAULT_ORDER
        hand.clear()
        queue.clear()
        hand.addAll(valid.subList(0, HAND_SIZE))
        queue.addAll(valid.subList(HAND_SIZE, 8))
        lastDefendAtMs = -100000L
        lastHogAtMs = -100000L
        lastHogSide = null
        supportPending = false
        lastBackSide = null
        lastBackAtMs = -100000L
        lastState = TacticalState.WAIT
        lastReason = "cycle reset"
    }

    /** 0 when Hog Rider is in hand, 1..4 for queue position, -1 if the cycle is inconsistent. */
    @Synchronized
    fun hogDistance(): Int {
        if (hand.contains(CardType.HOG_RIDER)) return 0
        val q = queue.indexOf(CardType.HOG_RIDER)
        return if (q >= 0) q + 1 else -1
    }

    @Synchronized
    fun describe(): String {
        return "Hand " + hand.joinToString(", ", "[", "]") { it.displayName } +
            " Queue " + queue.joinToString(", ", "[", "]") { it.displayName } +
            " HogDist " + hogDistance()
    }

    @Synchronized
    fun decide(obs: Observation): PlayDecision? {
        val dbl = obs.elapsedSec >= DOUBLE_ELIXIR_SEC
        val decision: PlayDecision? = if (obs.threat != LaneThreat.NONE) {
            defend(obs) ?: preventLeak(obs, dbl)
        } else {
            followUpSupport(obs)
                ?: preventLeak(obs, dbl)
                ?: counterPush(obs, dbl)
                ?: cycleToHog(obs, dbl)
                ?: buildBackline(obs, dbl)
                ?: fireballTowerValue(obs, dbl)
        }
        if (decision != null) {
            lastState = decision.state
            lastReason = decision.reason
        } else {
            lastState = if (obs.threat != LaneThreat.NONE) TacticalState.DEFEND else TacticalState.WAIT
            lastReason = waitReason(obs, dbl)
        }
        return decision
    }

    /** Rotates the cycle after a play was really executed by the gesture service. */
    @Synchronized
    fun commitPlay(decision: PlayDecision, nowMs: Long) {
        var slot = decision.handSlot
        if (slot !in hand.indices || hand[slot] != decision.card) slot = hand.indexOf(decision.card)
        if (slot < 0) return
        val played = hand[slot]
        val next = queue.removeAt(0)
        hand[slot] = next
        queue.add(played)

        if (decision.state == TacticalState.DEFEND) lastDefendAtMs = nowMs
        if (played == CardType.HOG_RIDER) {
            lastHogAtMs = nowMs
            lastHogSide = ZoneKeys.sideOf(decision.zoneKey)
            supportPending = true
        }
        if (played == CardType.ICE_SPIRIT && decision.zoneKey.startsWith("hog_")) supportPending = false
        if (decision.zoneKey.startsWith("backline_") || decision.zoneKey.startsWith("center_pull_")) {
            lastBackSide = ZoneKeys.sideOf(decision.zoneKey)
            lastBackAtMs = nowMs
        }
    }

    private fun waitReason(obs: Observation, dbl: Boolean): String {
        val dist = hogDistance()
        return when {
            obs.threat != LaneThreat.NONE -> "Threat ${obs.threat}: no efficient answer affordable yet or still settling"
            dist == 0 -> "Hog in hand, waiting for elixir ${f1(obs.elixir)} >= ${f1(pushThreshold(dbl))}"
            dist in 1..2 -> "Hog ${dist} cycle(s) away, waiting for healthy elixir"
            else -> "Hog ${dist} cycles away, banking elixir"
        }
    }

    private fun pushThreshold(dbl: Boolean): Float {
        val base = if (dbl) PUSH_BASE_DOUBLE else PUSH_BASE_SINGLE
        return (base + learner.getPushThresholdOffset()).coerceAtLeast(CardType.HOG_RIDER.cost + 0.6f)
    }

    private fun affordable(card: CardType, elixir: Float): Boolean = elixir >= card.cost + AFFORD_MARGIN

    private fun f1(v: Float): String = String.format(Locale.US, "%.1f", v)

    private fun bestSide(prefix: String): String {
        val left = "${prefix}_left"
        val right = "${prefix}_right"
        return if (learner.getZoneScore(left) >= learner.getZoneScore(right)) left else right
    }

    private fun build(
        card: CardType,
        zone: String,
        state: TacticalState,
        reason: String,
        obs: Observation
    ): PlayDecision? {
        val slot = hand.indexOf(card)
        if (slot < 0) return null
        return PlayDecision(card, slot, zone, state, reason, obs.elixir, obs.threat, hogDistance())
    }

    private fun defendSide(obs: Observation): String {
        return when (obs.threat) {
            LaneThreat.LEFT -> "left"
            LaneThreat.RIGHT -> "right"
            LaneThreat.BOTH -> if (obs.leftActivity >= obs.rightActivity) "left" else "right"
            LaneThreat.NONE -> if (learner.getZoneScore(ZoneKeys.CENTER_PULL_LEFT) >= learner.getZoneScore(ZoneKeys.CENTER_PULL_RIGHT)) "left" else "right"
        }
    }

    private fun byHint(hint: ThreatHint, rush: Float, general: Float, swarm: Float): Float {
        return when (hint) {
            ThreatHint.RUSH_OR_TANK -> rush
            ThreatHint.GENERAL -> general
            ThreatHint.SWARM -> swarm
        }
    }

    private fun candidate(card: CardType, zone: String, base: Float, why: String, obs: Observation): Candidate {
        val costPenalty = (card.cost - 2) * 0.35f * (1f - obs.intensity)
        return Candidate(card, zone, (base - costPenalty) * learner.getZoneScore(zone), why)
    }

    private fun defenseCandidate(card: CardType, side: String, opposite: String, obs: Observation): Candidate? {
        val hint = obs.hint
        return when (card) {
            CardType.CANNON -> candidate(
                card, "center_pull_$side", byHint(hint, 9.0f, 7.0f, 3.0f),
                "Cannon center pull vs $hint", obs
            )
            CardType.ICE_GOLEM -> candidate(
                card, "center_pull_$side", byHint(hint, 8.0f, 7.0f, 4.0f),
                "Ice Golem kite/pull vs $hint", obs
            )
            CardType.SKELETONS -> candidate(
                card, ZoneKeys.MID_DEFENSE, byHint(hint, 6.0f, 6.0f, 2.5f),
                "Skeletons cheap distraction vs $hint", obs
            )
            CardType.ICE_SPIRIT -> candidate(
                card, ZoneKeys.MID_DEFENSE, byHint(hint, 5.5f, 6.0f, 5.0f),
                "Ice Spirit freeze stall vs $hint", obs
            )
            CardType.MUSKETEER -> candidate(
                card, "backline_$opposite", byHint(hint, 5.5f, 6.0f, 5.5f),
                "Musketeer protected DPS from the opposite backline", obs
            )
            CardType.THE_LOG -> candidate(
                card, "spell_$side", byHint(hint, 3.5f, 5.0f, 9.5f),
                "The Log swarm clear and knockback", obs
            )
            CardType.FIREBALL -> {
                val clearValue = (hint == ThreatHint.SWARM && obs.intensity >= 0.55f) || obs.intensity >= 0.8f
                if (clearValue) {
                    candidate(card, "spell_$side", 7.5f, "Fireball on clustered threat", obs)
                } else {
                    null
                }
            }
            CardType.HOG_RIDER -> null
        }
    }

    private fun defend(obs: Observation): PlayDecision? {
        val settle = if (obs.intensity >= 0.7f) 1400L else 2200L
        if (obs.nowMs - lastDefendAtMs < settle) return null
        val side = defendSide(obs)
        val opposite = if (side == "left") "right" else "left"

        var best: Candidate? = null
        for (card in hand) {
            if (!affordable(card, obs.elixir)) continue
            val c = defenseCandidate(card, side, opposite, obs) ?: continue
            if (best == null || c.score > best.score) best = c
        }
        val chosen = best
        if (chosen != null) {
            return build(chosen.card, chosen.zone, TacticalState.DEFEND, chosen.why, obs)
        }

        if (hand.contains(CardType.HOG_RIDER) && obs.intensity >= 0.75f && affordable(CardType.HOG_RIDER, obs.elixir)) {
            return build(
                CardType.HOG_RIDER, "hog_$side", TacticalState.DEFEND,
                "Emergency stall with Hog Rider, no safer answer in hand", obs
            )
        }
        return null
    }

    private fun followUpSupport(obs: Observation): PlayDecision? {
        if (!supportPending) return null
        val age = obs.nowMs - lastHogAtMs
        if (age > SUPPORT_WINDOW_MS) {
            supportPending = false
            return null
        }
        val side = lastHogSide ?: return null
        if (!hand.contains(CardType.ICE_SPIRIT) || !affordable(CardType.ICE_SPIRIT, obs.elixir)) return null
        return build(
            CardType.ICE_SPIRIT, "hog_$side", TacticalState.COUNTER_PUSH,
            "Ice Spirit support behind Hog Rider (${age}ms after launch)", obs
        )
    }

    private fun cheapZone(card: CardType): String {
        return when (card) {
            CardType.ICE_GOLEM -> bestSide("center_pull")
            CardType.THE_LOG -> bestSide("spell")
            else -> ZoneKeys.MID_DEFENSE
        }
    }

    private fun preventLeak(obs: Observation, dbl: Boolean): PlayDecision? {
        val cap = if (dbl) CAP_DOUBLE else CAP_SINGLE
        if (obs.elixir < cap) return null
        var best: Candidate? = null
        for ((index, card) in CHEAP_PRIORITY.withIndex()) {
            if (!hand.contains(card) || !affordable(card, obs.elixir)) continue
            val zone = cheapZone(card)
            val score = (CHEAP_PRIORITY.size - index).toFloat() * learner.getZoneScore(zone)
            if (best == null || score > best.score) {
                best = Candidate(card, zone, score, "cycle")
            }
        }
        val chosen = best ?: return null
        return build(
            chosen.card, chosen.zone, TacticalState.PREVENT_LEAK,
            "Elixir ${f1(obs.elixir)} >= cap ${f1(cap)}: cycle ${chosen.card.displayName} instead of leaking", obs
        )
    }

    private fun counterPush(obs: Observation, dbl: Boolean): PlayDecision? {
        if (obs.threat != LaneThreat.NONE) return null
        if (!hand.contains(CardType.HOG_RIDER)) return null
        val threshold = pushThreshold(dbl)
        if (obs.elixir < threshold) return null

        var left = learner.getZoneScore(ZoneKeys.HOG_LEFT)
        var right = learner.getZoneScore(ZoneKeys.HOG_RIGHT)
        val back = lastBackSide
        if (back != null && obs.nowMs - lastBackAtMs < COMBO_WINDOW_MS) {
            if (back == "left") left += 0.15f else right += 0.15f
        }
        if (lastHogSide == "left") right *= 1.05f else if (lastHogSide == "right") left *= 1.05f
        val side = if (left >= right) "left" else "right"
        return build(
            CardType.HOG_RIDER, "hog_$side", TacticalState.COUNTER_PUSH,
            "Hog Rider push at elixir ${f1(obs.elixir)} >= ${f1(threshold)} (lane $side)", obs
        )
    }

    private fun cycleToHog(obs: Observation, dbl: Boolean): PlayDecision? {
        if (obs.threat != LaneThreat.NONE) return null
        val dist = hogDistance()
        if (dist !in 1..2) return null
        val healthy = if (dbl) HEALTHY_DOUBLE else HEALTHY_SINGLE
        if (obs.elixir < healthy) return null
        val reserve = CardType.HOG_RIDER.cost + 0.4f
        for (card in CHEAP_PRIORITY) {
            if (!hand.contains(card)) continue
            if (card.cost > 2 || !affordable(card, obs.elixir)) continue
            if (obs.elixir - card.cost < reserve) continue
            return build(
                card, cheapZone(card), TacticalState.CYCLE_TO_HOG,
                "Hog Rider is $dist cycle(s) away: cycle ${card.displayName} at elixir ${f1(obs.elixir)}", obs
            )
        }
        return null
    }

    private fun buildBackline(obs: Observation, dbl: Boolean): PlayDecision? {
        if (obs.threat != LaneThreat.NONE) return null
        if (!hand.contains(CardType.MUSKETEER)) return null
        val dist = hogDistance()
        if (dist in 0..2) return null
        val needed = if (dbl) 6.6f else 7.6f
        if (obs.elixir < needed) return null
        val zone = bestSide("backline")
        return build(
            CardType.MUSKETEER, zone, TacticalState.COUNTER_PUSH,
            "Musketeer backline value at elixir ${f1(obs.elixir)} while Hog is far in the queue", obs
        )
    }

    private fun fireballTowerValue(obs: Observation, dbl: Boolean): PlayDecision? {
        if (!dbl || obs.threat != LaneThreat.NONE) return null
        if (!hand.contains(CardType.FIREBALL) || hogDistance() == 0) return null
        if (obs.elixir < 9.6f) return null
        return build(
            CardType.FIREBALL, bestSide("spell"), TacticalState.PREVENT_LEAK,
            "Fireball tower chip value at overtime elixir cap", obs
        )
    }
}
