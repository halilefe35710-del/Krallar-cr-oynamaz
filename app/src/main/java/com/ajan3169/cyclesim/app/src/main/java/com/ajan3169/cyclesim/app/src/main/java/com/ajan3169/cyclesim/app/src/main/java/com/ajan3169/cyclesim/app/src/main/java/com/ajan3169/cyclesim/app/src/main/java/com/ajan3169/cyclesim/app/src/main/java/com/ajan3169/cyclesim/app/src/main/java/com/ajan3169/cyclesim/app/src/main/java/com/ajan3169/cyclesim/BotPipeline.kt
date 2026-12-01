package com.ajan3169.cyclesim

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Glue between screen frames, the tactical brain and gesture execution.
 * process() is called from the capture thread for each throttled frame.
 */
class BotPipeline(context: Context) {

    companion object {
        private const val TAG = "BotPipeline"
        private const val MIN_DECISION_GAP_MS = 750L
        private const val LOG_THROTTLE_MS = 4000L
    }

    private val appContext: Context = context.applicationContext
    private val learner = AdaptiveLearner.getInstance(appContext)
    private val engine = CycleEngine(learner)

    private var previousSignature: FrameSignature? = null
    private val elixirHistory = ArrayDeque<Float>()
    private var rawThreat = LaneThreat.NONE
    private var rawStreak = 0
    private var stableThreat = LaneThreat.NONE
    private var runStartMs = SystemClock.elapsedRealtime()
    private var clockOffsetSec = 0f
    private var lastDecisionAcceptedMs = 0L
    private var lastNoServiceLogMs = 0L
    private var lastInvalidLogMs = 0L
    private val awaitingPlay = AtomicBoolean(false)

    private val stateListener = StateListener { oldState, newState ->
        if (newState == RunState.RUNNING && oldState == RunState.STOPPED) beginRun()
        if (newState == RunState.STOPPED) endRun()
    }

    fun attach() {
        RunController.addCoreListener(stateListener)
    }

    fun detach() {
        RunController.removeCoreListener(stateListener)
    }

    @Synchronized
    private fun beginRun() {
        engine.reset(BotSettings.getOrder(appContext))
        runStartMs = SystemClock.elapsedRealtime()
        clockOffsetSec = BotSettings.getClockOffsetSec(appContext)
        previousSignature = null
        elixirHistory.clear()
        rawThreat = LaneThreat.NONE
        rawStreak = 0
        stableThreat = LaneThreat.NONE
        lastDecisionAcceptedMs = 0L
        awaitingPlay.set(false)
        AppLog.i(TAG, "Run started. Cycle: ${engine.describe()} | clock offset ${clockOffsetSec}s")
    }

    @Synchronized
    private fun endRun() {
        awaitingPlay.set(false)
        learner.finalizePendingMove(SystemClock.elapsedRealtime())
        previousSignature = null
        LiveStatus.update("Stopped. Press Start to resume analysis.", "stopped")
        AppLog.i(TAG, "Run stopped, pending work cleared")
    }

    @Synchronized
    fun process(bitmap: Bitmap, nowMs: Long) {
        val state = RunController.state
        if (state == RunState.STOPPED) return

        val config = CalibrationStore.get(appContext)
        val reading = ScreenAnalyzer.readElixir(bitmap, config)
        val lane = ScreenAnalyzer.analyzeLaneThreats(previousSignature, bitmap, config)
        previousSignature = lane.signature

        if (!reading.valid) {
            if (nowMs - lastInvalidLogMs > LOG_THROTTLE_MS) {
                lastInvalidLogMs = nowMs
                AppLog.w(TAG, "Elixir bar not detected (not in a match or calibration is off). No cards will be played.")
            }
            LiveStatus.update(
                "State $state | elixir bar not detected.\nOpen a match and check calibration.json.",
                "no elixir"
            )
            return
        }

        elixirHistory.addLast(reading.elixir)
        while (elixirHistory.size > 3) elixirHistory.removeFirst()
        val elixir = elixirHistory.sorted()[elixirHistory.size / 2]

        if (lane.threat == rawThreat) rawStreak++ else {
            rawThreat = lane.threat
            rawStreak = 1
        }
        if (rawStreak >= 2) stableThreat = rawThreat

        val elapsedSec = (nowMs - runStartMs) / 1000f + clockOffsetSec
        val obs = Observation(
            nowMs = nowMs,
            elapsedSec = elapsedSec,
            elixir = elixir,
            threat = stableThreat,
            intensity = lane.intensity,
            leftActivity = lane.leftActivity,
            rightActivity = lane.rightActivity,
            hint = lane.hint
        )
        learner.observeTick(obs)

        val full = String.format(
            Locale.US,
            "State %s | t=%ds %s | elixir %.1f%s\nThreat %s %.2f (%s) | tactic %s\n%s\nWhy: %s",
            state, elapsedSec.toInt(), if (elapsedSec >= CycleEngine.DOUBLE_ELIXIR_SEC) "(double)" else "(single)",
            elixir, if (reading.nearCap) " NEAR CAP" else if (reading.low) " LOW" else "",
            stableThreat, lane.intensity, lane.hint, engine.lastState, engine.describe(), engine.lastReason
        )
        val short = String.format(Locale.US, "E%.1f %s %s Hog:%d", elixir, stableThreat, engine.lastState, engine.hogDistance())
        LiveStatus.update(full, short)

        if (state != RunState.RUNNING) return
        if (awaitingPlay.get()) return
        if (nowMs - lastDecisionAcceptedMs < MIN_DECISION_GAP_MS) return

        val decision = engine.decide(obs) ?: return
        val service = HogAccessibilityService.instance
        if (service == null) {
            if (nowMs - lastNoServiceLogMs > LOG_THROTTLE_MS) {
                lastNoServiceLogMs = nowMs
                AppLog.w(TAG, "Accessibility service not connected, cannot play ${decision.card.displayName}")
            }
            return
        }

        val zone = config.zonePoint(decision.zoneKey)
        val jitterX = (Random.nextFloat() - 0.5f) * 0.016f
        val jitterY = (Random.nextFloat() - 0.5f) * 0.016f
        val targetX = (zone.x + jitterX).coerceIn(0.02f, 0.98f)
        val targetY = (zone.y + jitterY).coerceIn(0.02f, 0.98f)

        awaitingPlay.set(true)
        val accepted = service.playCard(decision.handSlot, targetX, targetY) { success ->
            onPlayResult(decision, obs, success)
        }
        if (accepted) {
            lastDecisionAcceptedMs = nowMs
            AppLog.i(
                TAG,
                "Decision ${decision.card.displayName} slot ${decision.handSlot} -> ${decision.zoneKey} [${decision.state}] ${decision.reason}"
            )
        } else {
            awaitingPlay.set(false)
        }
    }

    private fun onPlayResult(decision: PlayDecision, obs: Observation, success: Boolean) {
        try {
            if (success && RunController.state != RunState.STOPPED) {
                engine.commitPlay(decision, SystemClock.elapsedRealtime())
                learner.recordMove(decision, obs)
                AppLog.i(TAG, "Played ${decision.card.displayName}. Cycle now: ${engine.describe()}")
            } else {
                AppLog.w(TAG, "Play of ${decision.card.displayName} not completed (success=$success), cycle unchanged")
            }
        } finally {
            awaitingPlay.set(false)
        }
    }
}
