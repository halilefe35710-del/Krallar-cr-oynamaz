package com.ajan3169.cyclesim

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.CopyOnWriteArrayList

fun interface StateListener {
    fun onStateChanged(oldState: RunState, newState: RunState)
}

data class Readiness(val accessibility: Boolean, val overlay: Boolean, val capture: Boolean) {
    val allReady: Boolean
        get() = accessibility && overlay && capture

    fun missingText(): String {
        val missing = ArrayList<String>()
        if (!accessibility) missing.add("accessibility service")
        if (!overlay) missing.add("overlay permission")
        if (!capture) missing.add("screen capture")
        return if (missing.isEmpty()) "nothing" else missing.joinToString(", ")
    }
}

/**
 * Thread-safe STOPPED / RUNNING / PAUSED state machine shared by MainActivity, the floating overlay,
 * the gesture service and the capture pipeline.
 * Core listeners run synchronously on the calling thread (used to cancel pending work instantly);
 * UI listeners are always delivered on the main thread.
 */
object RunController {
    private const val TAG = "RunController"

    private val lock = Any()
    private val coreListeners = CopyOnWriteArrayList<StateListener>()
    private val uiListeners = CopyOnWriteArrayList<StateListener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var state: RunState = RunState.STOPPED
        private set

    /** Set by the UI when Start was pressed before screen capture existed. */
    @Volatile
    var pendingStartAfterCapture: Boolean = false

    fun addCoreListener(listener: StateListener) {
        coreListeners.addIfAbsent(listener)
    }

    fun removeCoreListener(listener: StateListener) {
        coreListeners.remove(listener)
    }

    fun addUiListener(listener: StateListener) {
        uiListeners.addIfAbsent(listener)
    }

    fun removeUiListener(listener: StateListener) {
        uiListeners.remove(listener)
    }

    fun readiness(context: Context): Readiness {
        return Readiness(
            accessibility = HogAccessibilityService.instance != null,
            overlay = Settings.canDrawOverlays(context),
            capture = ScreenCaptureService.isCapturing
        )
    }

    /** START (or resume from PAUSED) when accessibility, overlay and capture are all ready. */
    fun startIfReady(context: Context): Readiness {
        val readiness = readiness(context)
        if (readiness.allReady) {
            pendingStartAfterCapture = false
            transition(RunState.RUNNING)
        } else {
            AppLog.w(TAG, "Start blocked, missing: ${readiness.missingText()}")
        }
        return readiness
    }

    /** STOP: always allowed, cancels pending gestures through core listeners immediately. */
    fun stop() {
        pendingStartAfterCapture = false
        transition(RunState.STOPPED)
    }

    fun pause() {
        transition(RunState.PAUSED)
    }

    fun resume(context: Context) {
        if (state != RunState.PAUSED) return
        val readiness = readiness(context)
        if (!readiness.allReady) {
            AppLog.w(TAG, "Resume blocked, missing: ${readiness.missingText()}. Stopping.")
            stop()
            return
        }
        transition(RunState.RUNNING)
    }

    /** Called by the capture service once frames are flowing. */
    fun notifyCaptureReady(context: Context) {
        if (pendingStartAfterCapture) {
            AppLog.i(TAG, "Capture ready, completing pending Start")
            startIfReady(context)
        }
    }

    private fun transition(target: RunState): Boolean {
        val previous: RunState = synchronized(lock) {
            val current = state
            val allowed = when (target) {
                RunState.STOPPED -> current != RunState.STOPPED
                RunState.RUNNING -> current != RunState.RUNNING
                RunState.PAUSED -> current == RunState.RUNNING
            }
            if (allowed) {
                state = target
                current
            } else {
                return false
            }
        }
        AppLog.i(TAG, "State $previous -> $target")
        for (listener in coreListeners) {
            try {
                listener.onStateChanged(previous, target)
            } catch (e: Exception) {
                AppLog.e(TAG, "Core listener failed", e)
            }
        }
        val deliver = Runnable {
            for (listener in uiListeners) {
                try {
                    listener.onStateChanged(previous, target)
                } catch (e: Exception) {
                    AppLog.e(TAG, "UI listener failed", e)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) deliver.run() else mainHandler.post(deliver)
        return true
    }
}
