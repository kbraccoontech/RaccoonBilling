package io.github.kbraccoontech.raccoonbilling.model

/**
 * An ISO-8601 billing period from Play Console (`P1W`, `P1M`, `P3M`, `P6M`, `P1Y`, `P3D`, `P1Y6M` ...).
 * Pure Kotlin: parse once, then show or compare the period without touching strings in the UI.
 */
data class BillingPeriod(val years: Int = 0, val months: Int = 0, val weeks: Int = 0, val days: Int = 0) {

    val isZero: Boolean get() = years == 0 && months == 0 && weeks == 0 && days == 0

    /** Whole days of the period (a month = 30 days, a year = 365): only for rough ordering / trial length. */
    val approximateDays: Int get() = years * 365 + months * 30 + weeks * 7 + days

    /** The period expressed in months (a week = 7/30, a day = 1/30): to compare plans on the same scale. */
    val approximateMonths: Double get() = years * 12.0 + months + (weeks * 7 + days) / 30.0

    companion object {
        val NONE = BillingPeriod()
        private val FORMAT = Regex("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?$")

        /** `null` or an unreadable value gives [NONE]; a trial / one-time phase has no period. */
        fun parse(iso: String?): BillingPeriod {
            if (iso.isNullOrBlank()) return NONE
            val m = FORMAT.matchEntire(iso.trim()) ?: return NONE
            fun g(i: Int) = m.groupValues[i].toIntOrNull() ?: 0
            return BillingPeriod(years = g(1), months = g(2), weeks = g(3), days = g(4))
        }
    }
}
