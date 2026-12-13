package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.provider.ProviderId
import java.math.BigDecimal
import java.time.LocalDate

/** How urgently a person needs to look at a reconciliation result. */
public enum class AlertSeverity {
    /** A small or expected difference: review in the normal course of work. */
    WARNING,

    /** Tax may be under-reported, over-reported or reported twice: look at it today. */
    CRITICAL,
}

/** A reconciliation result that needs a person. */
public data class ReconciliationAlert(
    /** The most severe of the [mismatches]. */
    public val severity: AlertSeverity,
    /** The provider concerned. */
    public val providerId: ProviderId,
    /** The tax point date concerned. */
    public val taxDate: LocalDate,
    /** One line for a pager or a log: counts by kind, no customer data. */
    public val summary: String,
    /** The mismatches behind the alert. */
    public val mismatches: List<Mismatch>,
)

/** Where alerts go: a log, a chat channel, a pager. Implementations should not throw for a delivery problem. */
public fun interface AlertSink {
    /** Delivers [alert]. */
    public fun send(alert: ReconciliationAlert)
}

/**
 * Decides which mismatches deserve attention and how loudly.
 *
 * A missing, unexpected or duplicated record, or a currency disagreement, is always [AlertSeverity.CRITICAL]: each
 * means tax is wrong in kind, not just in cents. An amount difference is CRITICAL when it is larger than
 * [criticalMinorUnits] of the transaction's currency, and a WARNING otherwise; so is any difference on an estimate,
 * which is expected until the estimate is reconciled with the provider.
 */
public class AlertPolicy(
    /** An amount difference above this many minor units (100 = one dollar) is critical. */
    public val criticalMinorUnits: Int = DEFAULT_CRITICAL_MINOR_UNITS,
) {
    init {
        require(criticalMinorUnits >= 0) { "Critical threshold must not be negative, but was $criticalMinorUnits" }
    }

    /** The severity of one [mismatch]. */
    public fun severity(mismatch: Mismatch): AlertSeverity = when {
        mismatch.kind != MismatchKind.AMOUNT_DIFFERS -> AlertSeverity.CRITICAL
        mismatch.estimated -> AlertSeverity.WARNING
        exceedsThreshold(mismatch) -> AlertSeverity.CRITICAL
        else -> AlertSeverity.WARNING
    }

    /** The alert for [report], or null when the books agree. */
    public fun evaluate(report: ReconciliationReport): ReconciliationAlert? {
        if (report.isClean) return null
        val severity = report.mismatches.maxOf { severity(it) }
        val kinds = report.countsByKind().entries.joinToString(", ") { "${it.value} ${it.key}" }
        val noun = if (report.mismatches.size == 1) "mismatch" else "mismatches"
        return ReconciliationAlert(
            severity = severity,
            providerId = report.providerId,
            taxDate = report.taxDate,
            summary = "${report.mismatches.size} $noun for ${report.providerId} on ${report.taxDate} " +
                "(${report.committedCount} committed transactions, ${report.providerCount} provider records): $kinds",
            mismatches = report.mismatches,
        )
    }

    private fun exceedsThreshold(mismatch: Mismatch): Boolean {
        val difference = mismatch.difference ?: return true
        val limit = BigDecimal.ONE.movePointLeft(difference.minorUnits).multiply(BigDecimal(criticalMinorUnits))
        return difference.amount.abs() > limit
    }

    /** Defaults. */
    public companion object {
        /** One unit of a two-decimal currency. */
        public const val DEFAULT_CRITICAL_MINOR_UNITS: Int = 100
    }
}
