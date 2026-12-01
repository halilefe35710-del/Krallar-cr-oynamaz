package com.ajan3169.cyclesim

import android.graphics.Bitmap
import android.graphics.Color

/** Pure pixel analysis: elixir bar reading and left/right lane threat detection. */
object ScreenAnalyzer {
    private const val ELIXIR_SAMPLES = 48
    private const val GRID = 12
    private const val SUB = 4
    private const val MOTION_DELTA = 28
    const val LANE_THREAT_THRESHOLD = 0.2f
    const val NEAR_CAP_ELIXIR = 9.3f
    const val LOW_ELIXIR = 2.5f

    private fun isElixirPixel(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        return r > 140 && b > 120 && g < 120 && r - g > 60 && b - g > 50
    }

    private fun isEnemyRed(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        return r > 190 && g < 80 && b < 80
    }

    /** Samples the calibrated elixir bar span and converts the filled share into 0..10 elixir. */
    fun readElixir(bitmap: Bitmap, config: CalibrationConfig): ElixirReading {
        val w = bitmap.width
        val h = bitmap.height
        val invalid = ElixirReading(0f, 0f, nearCap = false, low = false, valid = false)
        if (w < 64 || h < 64) return invalid

        val startPx = (config.elixirStartX * w).toInt().coerceIn(0, w - 1)
        val endPx = (config.elixirEndX * w).toInt().coerceIn(0, w - 1)
        if (endPx - startPx < ELIXIR_SAMPLES) return invalid
        val cy = (config.elixirBarY * h).toInt().coerceIn(1, h - 2)
        val span = (endPx - startPx).toFloat()

        var lastMatch = -1
        var gap = 0
        var matches = 0
        for (i in 0 until ELIXIR_SAMPLES) {
            val x = (startPx + span * (i + 0.5f) / ELIXIR_SAMPLES).toInt().coerceIn(0, w - 1)
            var hit = false
            for (dy in -1..1) {
                if (isElixirPixel(bitmap.getPixel(x, cy + dy))) {
                    hit = true
                    break
                }
            }
            if (hit) {
                lastMatch = i
                gap = 0
                matches++
            } else {
                gap++
                if (lastMatch >= 0 && gap > 3) break
            }
        }
        if (matches < 2) return invalid

        val fill = ((lastMatch + 1).toFloat() / ELIXIR_SAMPLES).coerceIn(0f, 1f)
        val elixir = (fill * 10f).coerceIn(0f, 10f)
        return ElixirReading(fill, elixir, elixir >= NEAR_CAP_ELIXIR, elixir <= LOW_ELIXIR, true)
    }

    private class RegionSample(val luminance: IntArray, val redCells: Int)

    private fun sampleRegion(bitmap: Bitmap, rect: NormRect): RegionSample {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (rect.left * w).toInt().coerceIn(0, w - 1)
        val x1 = (rect.right * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (rect.top * h).toInt().coerceIn(0, h - 1)
        val y1 = (rect.bottom * h).toInt().coerceIn(y0 + 1, h)
        val cellW = (x1 - x0).toFloat() / GRID
        val cellH = (y1 - y0).toFloat() / GRID

        val lum = IntArray(GRID * GRID)
        var redCells = 0
        for (gy in 0 until GRID) {
            for (gx in 0 until GRID) {
                var sum = 0
                var red = 0
                for (sy in 0 until SUB) {
                    for (sx in 0 until SUB) {
                        val px = (x0 + cellW * (gx + (sx + 0.5f) / SUB)).toInt().coerceIn(0, w - 1)
                        val py = (y0 + cellH * (gy + (sy + 0.5f) / SUB)).toInt().coerceIn(0, h - 1)
                        val c = bitmap.getPixel(px, py)
                        sum += (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                        if (isEnemyRed(c)) red++
                    }
                }
                lum[gy * GRID + gx] = sum / (SUB * SUB)
                if (red >= 2) redCells++
            }
        }
        return RegionSample(lum, redCells)
    }

    fun computeSignature(bitmap: Bitmap, config: CalibrationConfig): FrameSignature {
        val left = sampleRegion(bitmap, config.leftThreatRegion)
        val right = sampleRegion(bitmap, config.rightThreatRegion)
        return FrameSignature(left.luminance, right.luminance, left.redCells, right.redCells)
    }

    private fun motion(previous: IntArray?, current: IntArray): Float {
        if (previous == null || previous.size != current.size) return 0f
        var changed = 0
        for (i in current.indices) {
            if (Math.abs(current[i] - previous[i]) > MOTION_DELTA) changed++
        }
        return changed.toFloat() / current.size
    }

    private fun activity(redCells: Int, motion: Float): Float {
        return if (redCells == 0) {
            minOf(0.3f, motion * 0.8f)
        } else {
            minOf(1f, 0.25f + redCells.toFloat() / (GRID * GRID) * 6f + motion * 1.5f)
        }
    }

    /**
     * Compares the previous frame signature with the current frame to classify lane threats.
     * Enemy red health bars drive detection, frame-to-frame change adds intensity.
     */
    fun analyzeLaneThreats(previous: FrameSignature?, currentBitmap: Bitmap, config: CalibrationConfig): LaneAnalysis {
        val current = computeSignature(currentBitmap, config)
        val leftMotion = motion(previous?.left, current.left)
        val rightMotion = motion(previous?.right, current.right)
        val leftActivity = activity(current.leftRedCells, leftMotion)
        val rightActivity = activity(current.rightRedCells, rightMotion)
        val leftOn = leftActivity >= LANE_THREAT_THRESHOLD
        val rightOn = rightActivity >= LANE_THREAT_THRESHOLD

        val threat = when {
            leftOn && rightOn -> LaneThreat.BOTH
            leftOn -> LaneThreat.LEFT
            rightOn -> LaneThreat.RIGHT
            else -> LaneThreat.NONE
        }
        val intensity = maxOf(leftActivity, rightActivity)
        val redCells = when (threat) {
            LaneThreat.LEFT -> current.leftRedCells
            LaneThreat.RIGHT -> current.rightRedCells
            LaneThreat.BOTH -> current.leftRedCells + current.rightRedCells
            LaneThreat.NONE -> 0
        }
        val strongestMotion = maxOf(leftMotion, rightMotion)
        val hint = when {
            threat == LaneThreat.NONE -> ThreatHint.GENERAL
            redCells >= 6 -> ThreatHint.SWARM
            redCells <= 3 && strongestMotion >= 0.06f -> ThreatHint.RUSH_OR_TANK
            else -> ThreatHint.GENERAL
        }
        return LaneAnalysis(threat, intensity, leftActivity, rightActivity, hint, current)
    }
}
