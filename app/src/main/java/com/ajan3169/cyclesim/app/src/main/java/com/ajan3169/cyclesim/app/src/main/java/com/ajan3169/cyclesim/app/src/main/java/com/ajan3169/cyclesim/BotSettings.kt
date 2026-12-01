package com.ajan3169.cyclesim

import android.content.Context

/** Small SharedPreferences wrapper for match setup: initial 8-card cycle order and match clock offset. */
object BotSettings {
    private const val PREFS = "bot_settings"
    private const val KEY_ORDER = "cycle_order"
    private const val KEY_OFFSET = "clock_offset_sec"

    val DEFAULT_ORDER: List<CardType> = listOf(
        CardType.HOG_RIDER,
        CardType.MUSKETEER,
        CardType.ICE_GOLEM,
        CardType.CANNON,
        CardType.SKELETONS,
        CardType.ICE_SPIRIT,
        CardType.THE_LOG,
        CardType.FIREBALL
    )

    /** Parses "Hog Rider, Musketeer, ..." into exactly the 8 distinct deck cards, or returns null. */
    fun parseOrder(text: String): List<CardType>? {
        val parts = text.split(',', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size != 8) return null
        val cards = parts.map { CardType.fromName(it) ?: return null }
        if (cards.toSet().size != 8) return null
        return cards
    }

    fun getOrder(context: Context): List<CardType> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ORDER, null)
        return if (raw == null) DEFAULT_ORDER else parseOrder(raw) ?: DEFAULT_ORDER
    }

    fun getOrderText(context: Context): String {
        return getOrder(context).joinToString(", ") { it.displayName }
    }

    fun setOrder(context: Context, text: String): Boolean {
        val parsed = parseOrder(text) ?: return false
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ORDER, parsed.joinToString(", ") { it.displayName })
            .apply()
        return true
    }

    fun getClockOffsetSec(context: Context): Float {
        return context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat(KEY_OFFSET, 0f)
    }

    fun setClockOffsetSec(context: Context, seconds: Float) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_OFFSET, seconds.coerceIn(0f, 600f))
            .apply()
    }
}
