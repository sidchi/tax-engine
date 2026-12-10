package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.domain.Money
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The days a charge pays for: from [start] (inclusive) to [end] (exclusive), so consecutive periods share a boundary
 * date without overlapping, and the length of a period is simply `end − start`.
 */
public data class ServicePeriod(
    /** First day of service. */
    public val start: LocalDate,
    /** The day after the last day of service. */
    public val end: LocalDate,
) {
    init {
        require(end > start) { "A service period must end after it starts, but was $start to $end" }
    }

    /** Number of days of service. */
    public val days: Long get() = ChronoUnit.DAYS.between(start, end)

    /** True when [date] is one of the days of service. */
    public operator fun contains(date: LocalDate): Boolean = date >= start && date < end

    /** True when the two periods share at least one day. */
    public fun overlaps(other: ServicePeriod): Boolean = start < other.end && other.start < end

    /**
     * The share of [amount], a price for this whole period, that pays for the days from [date] to the end.
     *
     * Proration is by calendar day, and [date] itself counts as unused: a change takes effect at the start of the
     * day. The result is rounded to the currency's minor unit once, with [mode], rather than rounding a daily price
     * and multiplying it, which would drift by several cents over a month.
     */
    public fun prorateFrom(date: LocalDate, amount: Money, mode: RoundingMode): Money {
        require(date in this) { "$date is outside the service period $start to $end" }
        val unused = BigDecimal.valueOf(ChronoUnit.DAYS.between(date, end))
        val share = amount.amount.multiply(unused).divide(BigDecimal.valueOf(days), amount.minorUnits, mode)
        return Money(share, amount.currency)
    }
}

/** How often a subscription bills. */
public enum class BillingInterval(
    /** Length of one period in months. */
    public val months: Long,
) {
    /** Every month. */
    MONTHLY(months = 1),

    /** Every three months. */
    QUARTERLY(months = 3),

    /** Every year. */
    ANNUAL(months = 12),
}

/**
 * The sequence of service periods of a subscription, anchored on the day it started paying.
 *
 * Every period is computed from the [anchor], never from the previous period. Chaining would let a short month move
 * the billing day permanently (31 Jan → 28 Feb → 28 Mar); computing from the anchor gives 31 Jan → 28 Feb → 31
     * Mar.
 *
 * A trial that converts to paid starts a new cycle anchored on the conversion date.
 */
public data class BillingCycle(
    /** First day of the first paid period. */
    public val anchor: LocalDate,
    /** Length of each period. */
    public val interval: BillingInterval,
) {
    /** The [index]th period, counting from 0 at the [anchor]. */
    public fun period(index: Int): ServicePeriod {
        require(index >= 0) { "Period index must not be negative, but was $index" }
        return ServicePeriod(boundary(index), boundary(index + 1))
    }

    /** The period [date] falls in; [date] must not be before the [anchor]. */
    public fun periodContaining(date: LocalDate): ServicePeriod {
        require(date >= anchor) { "$date is before the billing anchor $anchor" }
        // Whole months between is off by at most one period around month ends, so settle it by comparison.
        var index = (ChronoUnit.MONTHS.between(anchor, date) / interval.months).toInt()
        while (boundary(index + 1) <= date) index++
        return period(index)
    }

    private fun boundary(index: Int): LocalDate = anchor.plusMonths(index * interval.months)
}
