package com.ajan3169.cyclesim

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Executes two-step human-paced card plays with dispatchGesture and hosts the floating
 * Start / Pause / Stop overlay (TYPE_ACCESSIBILITY_OVERLAY).
 */
class HogAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "HogGesture"
        const val MIN_PLAY_GAP_MS = 700L
        private const val WATCHDOG_MS = 1800L

        @Volatile
        var instance: HogAccessibilityService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val gestureLock = Any()
    private var inFlight = false
    private var currentSession: PlaySession? = null
    private var lastPlayStartMs = -100000L

    private var windowManager: WindowManager? = null
    private var overlayRoot: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayLabel: TextView? = null
    private var overlayDetail: TextView? = null
    private var overlayPause: Button? = null

    private val coreListener = StateListener { _, newState ->
        AppLog.i(TAG, "Run state -> $newState")
        if (newState == RunState.STOPPED) cancelPendingPlay("stop requested")
    }
    private val uiListener = StateListener { _, _ -> updateOverlay() }
    private val statusListener = LogListener { main.post { updateOverlay() } }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        RunController.addCoreListener(coreListener)
        RunController.addUiListener(uiListener)
        LiveStatus.addListener(statusListener)
        createOverlay()
        updateOverlay()
        AppLog.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Events are intentionally unused: this service only performs gestures and hosts the overlay.
    }

    override fun onInterrupt() {
        cancelPendingPlay("accessibility interrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        if (instance === this) instance = null
        RunController.removeCoreListener(coreListener)
        RunController.removeUiListener(uiListener)
        LiveStatus.removeListener(statusListener)
        RunController.stop()
        cancelPendingPlay("service shutdown")
        removeOverlay()
    }

    // ------------------------------------------------------------------ gestures

    /**
     * Starts the two-step play. Returns true when the play was accepted; onResult is then invoked
     * exactly once on the main thread (true only if both taps completed).
     */
    fun playCard(slot: Int, targetNormX: Float, targetNormY: Float, onResult: (Boolean) -> Unit): Boolean {
        if (RunController.state != RunState.RUNNING) {
            AppLog.i(TAG, "Play skipped: run state is ${RunController.state}")
            return false
        }
        val size = DisplayUtils.realSize(this)
        val w = size.first
        val h = size.second
        val config = CalibrationStore.get(this)
        val slotPoint = config.slotPoint(slot)
        val sx = (slotPoint.x * w).toInt().coerceIn(0, w - 1)
        val sy = (slotPoint.y * h).toInt().coerceIn(0, h - 1)
        val ax = (targetNormX * w).toInt().coerceIn(0, w - 1)
        val ay = (targetNormY * h).toInt().coerceIn(0, h - 1)

        val now = SystemClock.elapsedRealtime()
        val session = PlaySession(slot, sx, sy, ax, ay, onResult)
        val skipReason: String? = synchronized(gestureLock) {
            if (inFlight) {
                "gesture already in flight"
            } else if (now - lastPlayStartMs < MIN_PLAY_GAP_MS) {
                "cooldown ${now - lastPlayStartMs}ms < ${MIN_PLAY_GAP_MS}ms"
            } else {
                inFlight = true
                lastPlayStartMs = now
                currentSession = session
                null
            }
        }
        if (skipReason != null) {
            AppLog.i(TAG, "Play skipped: $skipReason")
            return false
        }
        main.post { session.start() }
        return true
    }

    /** Cancels any pending second tap or in-flight play and clears the in-flight guard. */
    fun cancelPendingPlay(reason: String) {
        val toCancel = synchronized(gestureLock) {
            val c = currentSession
            currentSession = null
            inFlight = false
            c
        }
        if (toCancel != null) {
            AppLog.i(TAG, "Pending play cancelled: $reason")
            toCancel.finish(false)
        }
    }

    private fun dispatchTap(x: Int, y: Int, durationMs: Long, onDone: (Boolean) -> Unit): Boolean {
        return try {
            val path = Path()
            path.moveTo(x.toFloat(), y.toFloat())
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onDone(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onDone(false)
                }
            }
            dispatchGesture(gesture, callback, main)
        } catch (e: Exception) {
            AppLog.e(TAG, "dispatchGesture failed", e)
            false
        }
    }

    private inner class PlaySession(
        val slot: Int,
        val sx: Int,
        val sy: Int,
        val ax: Int,
        val ay: Int,
        val onResult: (Boolean) -> Unit
    ) {
        private val finished = AtomicBoolean(false)
        private val step2Runnable = Runnable { runStep2() }
        private val watchdogRunnable = Runnable {
            AppLog.w(TAG, "Gesture watchdog fired, releasing in-flight guard")
            finish(false)
        }

        fun start() {
            if (finished.get()) return
            main.postDelayed(watchdogRunnable, WATCHDOG_MS)
            val duration = Random.nextLong(50L, 71L)
            AppLog.i(TAG, "Step 1: select card slot $slot at ($sx,$sy) for ${duration}ms")
            val ok = dispatchTap(sx, sy, duration) { completed -> onStep1Done(completed) }
            if (!ok) finish(false)
        }

        private fun onStep1Done(completed: Boolean) {
            if (finished.get()) return
            if (!completed || RunController.state != RunState.RUNNING) {
                AppLog.i(TAG, "Step 1 aborted (completed=$completed, state=${RunController.state})")
                finish(false)
                return
            }
            val delay = Random.nextLong(95L, 131L)
            main.postDelayed(step2Runnable, delay)
        }

        private fun runStep2() {
            if (finished.get()) return
            if (RunController.state != RunState.RUNNING) {
                AppLog.i(TAG, "Step 2 skipped: run state changed to ${RunController.state}")
                finish(false)
                return
            }
            val duration = Random.nextLong(50L, 71L)
            AppLog.i(TAG, "Step 2: deploy at arena ($ax,$ay) for ${duration}ms")
            val ok = dispatchTap(ax, ay, duration) { completed -> finish(completed) }
            if (!ok) finish(false)
        }

        fun finish(success: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            main.removeCallbacks(step2Runnable)
            main.removeCallbacks(watchdogRunnable)
            synchronized(gestureLock) {
                if (currentSession === this) {
                    currentSession = null
                    inFlight = false
                }
            }
            AppLog.i(TAG, "Play finished: success=$success")
            try {
                onResult(success)
            } catch (e: Exception) {
                AppLog.e(TAG, "Play result callback failed", e)
            }
        }
    }

    // ------------------------------------------------------------------ overlay

    private fun createOverlay() {
        if (overlayRoot != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        val pad = (6 * density).toInt()

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.background = ContextCompat.getDrawable(this, R.drawable.overlay_bg)
        root.setPadding(pad, pad, pad, pad)

        val label = TextView(this)
        label.setTextColor(Color.WHITE)
        label.textSize = 11f
        label.text = "HogCycle: STOPPED"

        val detail = TextView(this)
        detail.setTextColor(0xFFB6C2D2.toInt())
        detail.textSize = 10f
        detail.text = "idle"

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL

        val startButton = makeOverlayButton("START", 0xFF1F9D55.toInt()) { onOverlayStart() }
        val pauseButton = makeOverlayButton("PAUSE", 0xFFB7791F.toInt()) { onOverlayPause() }
        val stopButton = makeOverlayButton("STOP", 0xFFC53030.toInt()) { RunController.stop() }
        row.addView(startButton)
        row.addView(pauseButton)
        row.addView(stopButton)

        root.addView(label)
        root.addView(detail)
        root.addView(row)

        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = (8 * density).toInt()
        params.y = (36 * density).toInt()

        label.setOnTouchListener(object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var touchX = 0f
            private var touchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = startX + (event.rawX - touchX).toInt()
                        params.y = startY + (event.rawY - touchY).toInt()
                        try {
                            wm.updateViewLayout(root, params)
                        } catch (e: IllegalArgumentException) {
                            AppLog.w(TAG, "Overlay move failed: ${e.message}")
                        }
                        return true
                    }
                }
                return false
            }
        })

        try {
            wm.addView(root, params)
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not add accessibility overlay", e)
            return
        }
        windowManager = wm
        overlayRoot = root
        overlayParams = params
        overlayLabel = label
        overlayDetail = detail
        overlayPause = pauseButton
        AppLog.i(TAG, "Floating overlay shown (drag the title to move it)")
    }

    private fun makeOverlayButton(text: String, color: Int, onClick: () -> Unit): Button {
        val density = resources.displayMetrics.density
        val button = Button(this)
        button.text = text
        button.textSize = 10f
        button.isAllCaps = false
        button.setTextColor(Color.WHITE)
        button.minHeight = 0
        button.minimumHeight = 0
        button.minWidth = 0
        button.minimumWidth = 0
        button.setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
        val bg = GradientDrawable()
        bg.setColor(color)
        bg.cornerRadius = 8 * density
        button.background = bg
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (30 * density).toInt())
        lp.marginEnd = (4 * density).toInt()
        button.layoutParams = lp
        button.setOnClickListener { onClick() }
        return button
    }

    private fun updateOverlay() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { updateOverlay() }
            return
        }
        val label = overlayLabel ?: return
        val state = RunController.state
        label.text = "HogCycle: $state (drag)"
        overlayDetail?.text = LiveStatus.shortText
        overlayPause?.text = if (state == RunState.PAUSED) "RESUME" else "PAUSE"
        overlayPause?.alpha = if (state == RunState.STOPPED) 0.4f else 1f
    }

    private fun onOverlayStart() {
        val readiness = RunController.startIfReady(this)
        if (readiness.allReady) return
        AppLog.w(TAG, "Overlay Start blocked, missing: ${readiness.missingText()}. Opening app.")
        val intent = Intent(this, MainActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        intent.putExtra(MainActivity.EXTRA_REQUEST_START, true)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not open MainActivity from overlay", e)
        }
    }

    private fun onOverlayPause() {
        when (RunController.state) {
            RunState.RUNNING -> RunController.pause()
            RunState.PAUSED -> RunController.resume(this)
            RunState.STOPPED -> AppLog.i(TAG, "Pause ignored: not running")
        }
    }

    private fun removeOverlay() {
        val root = overlayRoot
        val wm = windowManager
        if (root != null && wm != null) {
            try {
                wm.removeView(root)
            } catch (e: IllegalArgumentException) {
                AppLog.w(TAG, "Overlay already removed: ${e.message}")
            }
        }
        overlayRoot = null
        overlayParams = null
        overlayLabel = null
        overlayDetail = null
        overlayPause = null
        windowManager = null
    }
}
