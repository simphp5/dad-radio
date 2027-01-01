package com.fmbox.kodai

/** Decides when to speak. Each reminder is said at most [TIMES] times, [GAP_MS] apart, until the charger is changed. */
class ChargeReminder {
    enum class Say { CONNECT, REMOVE }

    private var current: Say? = null
    private var count = 0
    private var lastAt = 0L

    fun check(percent: Int, plugged: Boolean, now: Long): Say? {
        val need = when {
            percent in 0 until LOW && !plugged -> Say.CONNECT
            percent > HIGH && plugged -> Say.REMOVE
            else -> null
        }
        if (need != current) { current = need; count = 0 }
        if (need == null || count >= TIMES || (count > 0 && now - lastAt < GAP_MS)) return null
        count++
        lastAt = now
        return need
    }

    companion object {
        const val LOW = 30
        const val HIGH = 80
        const val TIMES = 3
        const val GAP_MS = 5 * 60_000L
    }
}
