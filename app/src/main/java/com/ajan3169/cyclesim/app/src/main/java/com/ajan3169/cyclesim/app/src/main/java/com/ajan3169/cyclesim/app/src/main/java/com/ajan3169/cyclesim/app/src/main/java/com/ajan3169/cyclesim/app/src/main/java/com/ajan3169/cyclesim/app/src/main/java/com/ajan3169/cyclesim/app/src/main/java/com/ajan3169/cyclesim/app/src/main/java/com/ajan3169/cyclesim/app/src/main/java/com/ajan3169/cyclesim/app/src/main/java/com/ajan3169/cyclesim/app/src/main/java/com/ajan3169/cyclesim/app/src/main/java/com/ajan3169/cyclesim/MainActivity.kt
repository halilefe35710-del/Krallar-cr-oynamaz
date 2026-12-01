package com.ajan3169.cyclesim

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_REQUEST_START = "extra_request_start"
        private const val TAG = "MainActivity"
    }

    private val ui = Handler(Looper.getMainLooper())

    @Volatile
    private var refreshQueued = false

    private lateinit var tvReadiness: TextView
    private lateinit var tvState: TextView
    private lateinit var tvLive: TextView
    private lateinit var tvLearn: TextView
    private lateinit var tvPro: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnPause: Button
    private lateinit var etOrder: EditText
    private lateinit var etOffset: EditText
    private lateinit var etProMatch: EditText
    private lateinit var etCalibration: EditText

    private val learner: AdaptiveLearner by lazy { AdaptiveLearner.getInstance(this) }
    private val pro: ProReplayAnalyzer by lazy { ProReplayAnalyzer.getInstance(this) }

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AppLog.i(TAG, "Screen capture consent granted, starting capture service")
            ScreenCaptureService.start(this, result.resultCode, data)
        } else {
            RunController.pendingStartAfterCapture = false
            AppLog.w(TAG, "Screen capture consent denied")
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
        scheduleRefresh()
    }

    private val notificationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        AppLog.i(TAG, "Notification permission granted=$granted")
    }

    private val stateListener = StateListener { _, _ -> scheduleRefresh() }
    private val logListener = LogListener { scheduleRefresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        bindActions()
        loadFields()
        requestNotificationPermissionIfNeeded()
        addOnNewIntentListener { newIntent -> handleIntent(newIntent) }
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        RunController.addUiListener(stateListener)
        AppLog.addListener(logListener)
        LiveStatus.addListener(logListener)
    }

    override fun onStop() {
        RunController.removeUiListener(stateListener)
        AppLog.removeListener(logListener)
        LiveStatus.removeListener(logListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun bindViews() {
        tvReadiness = findViewById(R.id.tvReadiness)
        tvState = findViewById(R.id.tvState)
        tvLive = findViewById(R.id.tvLive)
        tvLearn = findViewById(R.id.tvLearn)
        tvPro = findViewById(R.id.tvPro)
        tvLog = findViewById(R.id.tvLog)
        btnPause = findViewById(R.id.btnPause)
        etOrder = findViewById(R.id.etOrder)
        etOffset = findViewById(R.id.etOffset)
        etProMatch = findViewById(R.id.etProMatch)
        etCalibration = findViewById(R.id.etCalibration)
    }

    private fun bindActions() {
        findViewById<Button>(R.id.btnAccessibility).setOnClickListener { openAccessibilitySettings() }
        findViewById<Button>(R.id.btnOverlay).setOnClickListener { requestOverlayPermission() }
        findViewById<Button>(R.id.btnCapture).setOnClickListener { launchProjectionRequest() }
        findViewById<Button>(R.id.btnStart).setOnClickListener { requestStartFlow() }
        btnPause.setOnClickListener {
            when (RunController.state) {
                RunState.RUNNING -> RunController.pause()
                RunState.PAUSED -> RunController.resume(this)
                RunState.STOPPED -> Toast.makeText(this, "Not running", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener { RunController.stop() }
        findViewById<Button>(R.id.btnReleaseCapture).setOnClickListener {
            RunController.stop()
            stopService(Intent(this, ScreenCaptureService::class.java))
            AppLog.i(TAG, "Screen capture release requested")
            scheduleRefresh()
        }
        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener { saveMatchSetup() }
        findViewById<Button>(R.id.btnResetLearning).setOnClickListener {
            learner.resetLearning()
            scheduleRefresh()
        }
        findViewById<Button>(R.id.btnProSample).setOnClickListener {
            runProAnalysis { pro.analyzeSample() }
        }
        findViewById<Button>(R.id.btnProCustom).setOnClickListener {
            val text = etProMatch.text.toString()
            runProAnalysis {
                val parsed = ProReplayAnalyzer.parseMatches(text)
                for (err in parsed.errors) AppLog.w(TAG, "Pro input: $err")
                if (parsed.matches.isEmpty()) {
                    AppLog.w(TAG, "No valid pro matches found in the pasted text")
                    null
                } else {
                    pro.analyzeMatches(parsed.matches)
                }
            }
        }
        findViewById<Button>(R.id.btnProReset).setOnClickListener {
            pro.reset()
            scheduleRefresh()
        }
        findViewById<Button>(R.id.btnSaveCalibration).setOnClickListener { saveCalibration() }
        findViewById<Button>(R.id.btnResetCalibration).setOnClickListener {
            val defaults = CalibrationStore.reset(this)
            etCalibration.setText(defaults.toJson().toString(2))
            scheduleRefresh()
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener { AppLog.clear() }
    }

    private fun loadFields() {
        etOrder.setText(BotSettings.getOrderText(this))
        val offset = BotSettings.getClockOffsetSec(this)
        etOffset.setText(if (offset == 0f) "" else offset.toString())
        etCalibration.setText(CalibrationStore.get(this).toJson().toString(2))
    }

    private fun handleIntent(intent: Intent?) {
        if (intent != null && intent.getBooleanExtra(EXTRA_REQUEST_START, false)) {
            intent.removeExtra(EXTRA_REQUEST_START)
            requestStartFlow()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openAccessibilitySettings() {
        Toast.makeText(this, "Enable \"HogCycleSim Gesture Service\"", Toast.LENGTH_LONG).show()
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun requestOverlayPermission() {
        if (Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        startActivity(intent)
    }

    private fun launchProjectionRequest() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        captureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun requestStartFlow() {
        val readiness = RunController.startIfReady(this)
        if (readiness.allReady) {
            Toast.makeText(this, "Running", Toast.LENGTH_SHORT).show()
            return
        }
        if (!readiness.accessibility) {
            AppLog.w(TAG, "Start needs the accessibility service")
            openAccessibilitySettings()
            return
        }
        if (!readiness.overlay) {
            AppLog.w(TAG, "Start needs overlay permission")
            requestOverlayPermission()
            return
        }
        if (!readiness.capture) {
            AppLog.i(TAG, "Start needs screen capture, requesting MediaProjection consent")
            RunController.pendingStartAfterCapture = true
            launchProjectionRequest()
        }
    }

    private fun saveMatchSetup() {
        val orderOk = BotSettings.setOrder(this, etOrder.text.toString())
        if (!orderOk) {
            Toast.makeText(this, "Order needs the 8 deck cards exactly once each", Toast.LENGTH_LONG).show()
            return
        }
        val offsetText = etOffset.text.toString().trim()
        val offset = if (offsetText.isEmpty()) 0f else offsetText.toFloatOrNull()
        if (offset == null) {
            Toast.makeText(this, "Clock offset must be a number", Toast.LENGTH_LONG).show()
            return
        }
        BotSettings.setClockOffsetSec(this, offset)
        etOrder.setText(BotSettings.getOrderText(this))
        AppLog.i(TAG, "Match setup saved. It applies on the next Start.")
        Toast.makeText(this, "Saved. Applies on next Start", Toast.LENGTH_SHORT).show()
    }

    private fun saveCalibration() {
        val config = CalibrationConfig.fromJsonText(etCalibration.text.toString())
        if (config == null) {
            Toast.makeText(this, "Invalid calibration JSON", Toast.LENGTH_LONG).show()
            return
        }
        CalibrationStore.save(this, config)
        etCalibration.setText(config.toJson().toString(2))
        AppLog.i(TAG, "Calibration saved")
        Toast.makeText(this, "Calibration saved", Toast.LENGTH_SHORT).show()
    }

    private fun runProAnalysis(work: () -> ProInsights?) {
        Thread {
            try {
                val insights = work()
                if (insights != null) {
                    AppLog.i(TAG, "Pro study updated: ${insights.matches} matches, avg Hog launch elixir ${"%.1f".format(insights.avgHogLaunchElixir)}")
                }
            } catch (e: Exception) {
                AppLog.e(TAG, "Pro analysis failed", e)
            }
            runOnUiThread { refreshUi() }
        }.start()
    }

    private fun scheduleRefresh() {
        if (refreshQueued) return
        refreshQueued = true
        ui.postDelayed({
            refreshQueued = false
            refreshUi()
        }, 200L)
    }

    private fun refreshUi() {
        val r = RunController.readiness(this)
        tvReadiness.text = "Accessibility: ${mark(r.accessibility)}   Overlay: ${mark(r.overlay)}   Capture: ${mark(r.capture)}"
        val state = RunController.state
        tvState.text = "State: $state"
        btnPause.text = if (state == RunState.PAUSED) "Resume" else "Pause"
        tvLive.text = LiveStatus.text
        tvLearn.text = learner.getSummaryText() + "\n" + learner.getDetailedStatsText()
        tvPro.text = pro.getProInsightsSummary()
        tvLog.text = AppLog.snapshot(150)
    }

    private fun mark(ok: Boolean): String = if (ok) "OK" else "MISSING"
}
