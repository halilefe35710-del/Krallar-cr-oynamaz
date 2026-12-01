package com.ajan3169.cyclesim

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class NormPoint(val x: Float, val y: Float)

data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Normalized (0.0..1.0) screen calibration for card slots, elixir bar, threat regions and tactical zones. */
data class CalibrationConfig(
    val cardSlots: List<NormPoint>,
    val elixirStartX: Float,
    val elixirEndX: Float,
    val elixirBarY: Float,
    val leftThreatRegion: NormRect,
    val rightThreatRegion: NormRect,
    val zones: Map<String, NormPoint>
) {

    fun slotPoint(slot: Int): NormPoint = cardSlots[slot.coerceIn(0, cardSlots.lastIndex)]

    fun zonePoint(key: String): NormPoint = zones[key] ?: DEFAULT_ZONES[key] ?: NormPoint(0.5f, 0.62f)

    fun toJson(): JSONObject {
        val root = JSONObject()
        val slots = JSONArray()
        for (p in cardSlots) slots.put(pointToJson(p))
        root.put("cardSlots", slots)
        val bar = JSONObject()
        bar.put("startX", elixirStartX.toDouble())
        bar.put("endX", elixirEndX.toDouble())
        bar.put("y", elixirBarY.toDouble())
        root.put("elixirBar", bar)
        root.put("leftThreatRegion", rectToJson(leftThreatRegion))
        root.put("rightThreatRegion", rectToJson(rightThreatRegion))
        val z = JSONObject()
        for (key in ZoneKeys.CALIBRATED) z.put(key, pointToJson(zonePoint(key)))
        root.put("zones", z)
        return root
    }

    companion object {
        val DEFAULT_ZONES: Map<String, NormPoint> = mapOf(
            ZoneKeys.BRIDGE_LEFT to NormPoint(0.27f, 0.47f),
            ZoneKeys.BRIDGE_RIGHT to NormPoint(0.73f, 0.47f),
            ZoneKeys.HOG_LEFT to NormPoint(0.27f, 0.52f),
            ZoneKeys.HOG_RIGHT to NormPoint(0.73f, 0.52f),
            ZoneKeys.CENTER_PULL_LEFT to NormPoint(0.42f, 0.59f),
            ZoneKeys.CENTER_PULL_RIGHT to NormPoint(0.58f, 0.59f),
            ZoneKeys.MID_DEFENSE to NormPoint(0.50f, 0.65f),
            ZoneKeys.BACKLINE_LEFT to NormPoint(0.30f, 0.74f),
            ZoneKeys.BACKLINE_RIGHT to NormPoint(0.70f, 0.74f),
            ZoneKeys.SPELL_LEFT to NormPoint(0.30f, 0.56f),
            ZoneKeys.SPELL_RIGHT to NormPoint(0.70f, 0.56f)
        )

        fun defaults(): CalibrationConfig = CalibrationConfig(
            cardSlots = listOf(
                NormPoint(0.305f, 0.905f),
                NormPoint(0.485f, 0.905f),
                NormPoint(0.665f, 0.905f),
                NormPoint(0.845f, 0.905f)
            ),
            elixirStartX = 0.21f,
            elixirEndX = 0.97f,
            elixirBarY = 0.975f,
            leftThreatRegion = NormRect(0.10f, 0.40f, 0.47f, 0.72f),
            rightThreatRegion = NormRect(0.53f, 0.40f, 0.90f, 0.72f),
            zones = DEFAULT_ZONES
        )

        private fun clamp01(v: Double, fallback: Float): Float {
            if (v.isNaN()) return fallback
            return v.toFloat().coerceIn(0f, 1f)
        }

        private fun pointToJson(p: NormPoint): JSONObject {
            val o = JSONObject()
            o.put("x", p.x.toDouble())
            o.put("y", p.y.toDouble())
            return o
        }

        private fun rectToJson(r: NormRect): JSONObject {
            val o = JSONObject()
            o.put("l", r.left.toDouble())
            o.put("t", r.top.toDouble())
            o.put("r", r.right.toDouble())
            o.put("b", r.bottom.toDouble())
            return o
        }

        private fun readPoint(o: JSONObject?, fallback: NormPoint): NormPoint {
            if (o == null) return fallback
            return NormPoint(clamp01(o.optDouble("x", Double.NaN), fallback.x), clamp01(o.optDouble("y", Double.NaN), fallback.y))
        }

        private fun readRect(o: JSONObject?, fallback: NormRect): NormRect {
            if (o == null) return fallback
            val l = clamp01(o.optDouble("l", Double.NaN), fallback.left)
            val t = clamp01(o.optDouble("t", Double.NaN), fallback.top)
            val r = clamp01(o.optDouble("r", Double.NaN), fallback.right)
            val b = clamp01(o.optDouble("b", Double.NaN), fallback.bottom)
            return if (r > l + 0.02f && b > t + 0.02f) NormRect(l, t, r, b) else fallback
        }

        fun fromJson(root: JSONObject): CalibrationConfig {
            val d = defaults()
            val slotsJson = root.optJSONArray("cardSlots")
            val slots = ArrayList<NormPoint>()
            for (i in 0 until 4) {
                slots.add(readPoint(slotsJson?.optJSONObject(i), d.cardSlots[i]))
            }
            val bar = root.optJSONObject("elixirBar")
            var startX = clamp01(bar?.optDouble("startX", Double.NaN) ?: Double.NaN, d.elixirStartX)
            var endX = clamp01(bar?.optDouble("endX", Double.NaN) ?: Double.NaN, d.elixirEndX)
            val barY = clamp01(bar?.optDouble("y", Double.NaN) ?: Double.NaN, d.elixirBarY)
            if (endX <= startX + 0.05f) {
                startX = d.elixirStartX
                endX = d.elixirEndX
            }
            val zonesJson = root.optJSONObject("zones")
            val zones = HashMap<String, NormPoint>()
            for (key in ZoneKeys.CALIBRATED) {
                zones[key] = readPoint(zonesJson?.optJSONObject(key), DEFAULT_ZONES.getValue(key))
            }
            return CalibrationConfig(
                cardSlots = slots,
                elixirStartX = startX,
                elixirEndX = endX,
                elixirBarY = barY,
                leftThreatRegion = readRect(root.optJSONObject("leftThreatRegion"), d.leftThreatRegion),
                rightThreatRegion = readRect(root.optJSONObject("rightThreatRegion"), d.rightThreatRegion),
                zones = zones
            )
        }

        fun fromJsonText(text: String): CalibrationConfig? {
            return try {
                fromJson(JSONObject(text))
            } catch (e: Exception) {
                AppLog.e("Calibration", "Invalid calibration JSON", e)
                null
            }
        }
    }
}

/** Thread-safe persistence of calibration.json in the app's private files directory. */
object CalibrationStore {
    private const val TAG = "Calibration"
    private const val FILE_NAME = "calibration.json"

    @Volatile
    private var cached: CalibrationConfig? = null

    fun get(context: Context): CalibrationConfig {
        val existing = cached
        if (existing != null) return existing
        synchronized(this) {
            val again = cached
            if (again != null) return again
            val loaded = load(context.applicationContext)
            cached = loaded
            return loaded
        }
    }

    fun save(context: Context, config: CalibrationConfig) {
        synchronized(this) {
            writeFile(File(context.applicationContext.filesDir, FILE_NAME), config)
            cached = config
        }
    }

    fun reset(context: Context): CalibrationConfig {
        val defaults = CalibrationConfig.defaults()
        save(context, defaults)
        AppLog.i(TAG, "Calibration reset to defaults")
        return defaults
    }

    private fun load(context: Context): CalibrationConfig {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.exists()) {
            val defaults = CalibrationConfig.defaults()
            writeFile(file, defaults)
            return defaults
        }
        return try {
            CalibrationConfig.fromJsonText(file.readText()) ?: CalibrationConfig.defaults()
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not read calibration.json, using defaults", e)
            CalibrationConfig.defaults()
        }
    }

    private fun writeFile(file: File, config: CalibrationConfig) {
        try {
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(config.toJson().toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(config.toJson().toString(2))
                tmp.delete()
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not write calibration.json", e)
        }
    }
}
