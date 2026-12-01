package com.ajan3169.cyclesim

import java.util.Locale

enum class RunState { STOPPED, RUNNING, PAUSED }

enum class LaneThreat { NONE, LEFT, RIGHT, BOTH }

enum class ThreatHint { SWARM, RUSH_OR_TANK, GENERAL }

enum class TacticalState { WAIT, PREVENT_LEAK, DEFEND, CYCLE_TO_HOG, COUNTER_PUSH }

enum class MatchOutcome { WIN, LOSS, DRAW }

enum class CardRole {
    WIN_CONDITION,
    BACKLINE_DPS,
    CENTER_KITE,
    CENTER_BUILDING,
    CHEAP_CYCLE_DISTRACT,
    CHEAP_CYCLE_FREEZE,
    LANE_SPELL,
    AREA_SPELL
}

/** The exact 8-card 2.6 Hog Cycle deck. */
enum class CardType(val displayName: String, val cost: Int, val role: CardRole) {
    HOG_RIDER("Hog Rider", 4, CardRole.WIN_CONDITION),
    MUSKETEER("Musketeer", 4, CardRole.BACKLINE_DPS),
    ICE_GOLEM("Ice Golem", 2, CardRole.CENTER_KITE),
    CANNON("Cannon", 3, CardRole.CENTER_BUILDING),
    SKELETONS("Skeletons", 1, CardRole.CHEAP_CYCLE_DISTRACT),
    ICE_SPIRIT("Ice Spirit", 1, CardRole.CHEAP_CYCLE_FREEZE),
    THE_LOG("The Log", 2, CardRole.LANE_SPELL),
    FIREBALL("Fireball", 4, CardRole.AREA_SPELL);

    val isCheapCycle: Boolean
        get() = this == SKELETONS || this == ICE_SPIRIT || this == ICE_GOLEM

    companion object {
        private fun squash(s: String): String = s.lowercase(Locale.US).filter { it.isLetter() }

        fun fromName(raw: String): CardType? {
            val key = squash(raw)
            if (key == "log") return THE_LOG
            return values().firstOrNull { squash(it.displayName) == key }
        }
    }
}

object ZoneKeys {
    const val BRIDGE_LEFT = "bridge_left"
    const val BRIDGE_RIGHT = "bridge_right"
    const val HOG_LEFT = "hog_left"
    const val HOG_RIGHT = "hog_right"
    const val CENTER_PULL_LEFT = "center_pull_left"
    const val CENTER_PULL_RIGHT = "center_pull_right"
    const val MID_DEFENSE = "mid_defense"
    const val BACKLINE_LEFT = "backline_left"
    const val BACKLINE_RIGHT = "backline_right"
    const val SPELL_LEFT = "spell_left"
    const val SPELL_RIGHT = "spell_right"

    /** Every zone stored in calibration.json. */
    val CALIBRATED: List<String> = listOf(
        BRIDGE_LEFT, BRIDGE_RIGHT, HOG_LEFT, HOG_RIGHT, CENTER_PULL_LEFT, CENTER_PULL_RIGHT,
        MID_DEFENSE, BACKLINE_LEFT, BACKLINE_RIGHT, SPELL_LEFT, SPELL_RIGHT
    )

    /** Zones the engine can actually deploy to (learned and studied). */
    val PLAY_ZONES: List<String> = listOf(
        HOG_LEFT, HOG_RIGHT, CENTER_PULL_LEFT, CENTER_PULL_RIGHT, MID_DEFENSE,
        BACKLINE_LEFT, BACKLINE_RIGHT, SPELL_LEFT, SPELL_RIGHT
    )

    fun sideOf(zoneKey: String): String = if (zoneKey.endsWith("left")) "left" else "right"
}

data class ElixirReading(
    val fillRatio: Float,
    val elixir: Float,
    val nearCap: Boolean,
    val low: Boolean,
    val valid: Boolean
)

/** Downsampled luminance grids and enemy-red cell counts for both lane regions. */
class FrameSignature(
    val left: IntArray,
    val right: IntArray,
    val leftRedCells: Int,
    val rightRedCells: Int
)

data class LaneAnalysis(
    val threat: LaneThreat,
    val intensity: Float,
    val leftActivity: Float,
    val rightActivity: Float,
    val hint: ThreatHint,
    val signature: FrameSignature
)

data class Observation(
    val nowMs: Long,
    val elapsedSec: Float,
    val elixir: Float,
    val threat: LaneThreat,
    val intensity: Float,
    val leftActivity: Float,
    val rightActivity: Float,
    val hint: ThreatHint
)

data class PlayDecision(
    val card: CardType,
    val handSlot: Int,
    val zoneKey: String,
    val state: TacticalState,
    val reason: String,
    val elixirBefore: Float,
    val threat: LaneThreat,
    val hogDistance: Int
)
