package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ProviderId
import java.time.Instant
import java.time.LocalDate
import java.util.Currency

/** How the engine's books and the provider's disagree about one transaction. */
public enum class MismatchKind {
    /** Both have the transaction in the same currency, with different net tax (beyond the tolerance). */
    AMOUNT_DIFFERS,

    /** Both have the transaction, in different currencies. */
    CURRENCY_DIFFERS,

    /** The engine committed the transaction; the provider has no record of it, so it would go unreported. */
    MISSING_AT_PROVIDER,

    /** The provider has a record the engine does not count as committed (voided, never committed, or unknown). */
    NOT_COMMITTED_LOCALLY,

    /** The provider holds more than one record for the transaction, so its tax would be reported twice. */
    DUPLICATE_AT_PROVIDER,
}

/** One disagreement. Carries ids and amounts only, never addresses, so reports are safe to log and alert on. */
public data class Mismatch(
    /** The transaction concerned. */
    public val transactionId: TransactionId,
    /** What kind of disagreement it is. */
    public val kind: MismatchKind,
    /** The engine's net tax for the transaction; null when the engine does not count it as committed. */
    public val committedTax: Money?,
    /** The provider's net tax; null when the provider has no record. For a duplicate, the first record's. */
    public val providerTax: Money?,
    /** True when the engine's figure is an estimate from cached rates, so a difference is expected for now. */
    public val estimated: Boolean = false,
) {
    /** Provider minus engine, when both are known and in the same currency. */
    public val difference: Money?
        get() = if (committedTax != null && providerTax != null && committedTax.currency == providerTax.currency) {
            providerTax - committedTax
        } else {
            null
        }
}

/** The engine's and the provider's net tax summed over one currency. */
public data class CurrencyTotals(
    /** The currency. */
    public val currency: Currency,
    /** Net tax over every transaction the engine counts as committed. */
    public val committed: Money,
    /** Net tax over every record the provider returned (duplicates included). */
    public val provider: Money,
) {
    /** Provider minus engine; zero when the books agree. */
    public val difference: Money get() = provider - committed
}

/**
 * The result of comparing one provider's committed tax with its own records for one tax point date.
 *
 * It describes the books at [generatedAt]: refunds issued later change the engine's net tax (and, once the
 * provider has them, its records), so a report is a point-in-time statement, not a live view.
 */
public data class ReconciliationReport(
    /** The provider compared. */
    public val providerId: ProviderId,
    /** The tax point date compared. */
    public val taxDate: LocalDate,
    /** When the comparison ran. */
    public val generatedAt: Instant,
    /** Transactions the engine counts as committed for the date. */
    public val committedCount: Int,
    /** Records the provider returned for the date. */
    public val providerCount: Int,
    /** Committed transactions whose provider record agrees within the tolerance. */
    public val matchedCount: Int,
    /** Every disagreement, in a stable order. */
    public val mismatches: List<Mismatch>,
    /** Totals per currency, ordered by currency code. */
    public val totals: List<CurrencyTotals>,
) {
    /** True when nothing disagrees. */
    public val isClean: Boolean get() = mismatches.isEmpty()

    /** How many mismatches there are of each kind. */
    public fun countsByKind(): Map<MismatchKind, Int> =
        mismatches.groupingBy { it.kind }.eachCount().toSortedMap()
}
