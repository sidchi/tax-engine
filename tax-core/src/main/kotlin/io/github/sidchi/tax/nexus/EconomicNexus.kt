package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.sum
import java.time.LocalDate
import java.util.Currency
import java.util.concurrent.ConcurrentHashMap

/** What the seller has sold into one jurisdiction over a window: the input to an economic-nexus test. */
public data class SalesActivity(
    /** Net sales in the ledger currency; refunds reduce it. */
    public val sales: Money,
    /** Number of transactions, as defined by the ledger's entries. */
    public val transactionCount: Int,
) {
    init {
        require(transactionCount >= 0) { "Transaction count must not be negative, but was $transactionCount" }
    }
}

/**
 * A jurisdiction's economic-nexus threshold: a sales amount, a transaction count, or both, where reaching either one
 * creates an obligation to register and collect.
 *
 * Jurisdictions disagree on whether the line is "meets" or "exceeds", so [inclusive] says which this one uses.
 * It defaults to true, the cautious reading: collecting a sale early is a correctable overcharge, collecting late is
 * an assessment.
 */
public data class EconomicThreshold(
    /** Sales amount that triggers nexus, or null when only the transaction count applies. */
    public val salesAmount: Money?,
    /** Transaction count that triggers nexus, or null when only the sales amount applies. */
    public val transactionCount: Int?,
    /** True when reaching the figure is enough; false when it must be exceeded. */
    public val inclusive: Boolean = true,
) {
    init {
        require(salesAmount != null || transactionCount != null) { "A threshold needs a sales amount or a count" }
        require(salesAmount == null || salesAmount.amount.signum() > 0) { "Threshold sales must be positive" }
        require(transactionCount == null || transactionCount > 0) { "Threshold count must be positive" }
    }

    /**
     * True when [activity] meets this threshold.
     *
     * @throws IllegalArgumentException if the activity is in a different currency than the sales threshold.
     */
    public fun isMetBy(activity: SalesActivity): Boolean {
        val salesMet = salesAmount != null && reaches(activity.sales.compareTo(salesAmount))
        val countMet = transactionCount != null && reaches(activity.transactionCount.compareTo(transactionCount))
        return salesMet || countMet
    }

    private fun reaches(comparison: Int): Boolean = if (inclusive) comparison >= 0 else comparison > 0
}

/** One sale (or refund) the seller made into a [jurisdiction], as recorded for threshold tracking. */
public data class SalesEntry(
    /**
     * Idempotency key, normally the committed transaction's id plus the jurisdiction. Replaying an entry with the
     * same key and content is a no-op, so retries and redeliveries never double-count towards a threshold.
     */
    public val key: String,
    /** The jurisdiction the sale is sourced to. */
    public val jurisdiction: Jurisdiction,
    /** The tax point of the sale. */
    public val date: LocalDate,
    /** Net sales amount; negative for a refund. */
    public val amount: Money,
    /**
     * How many transactions this entry adds: 1 for a sale, 0 for a refund (a refund does not undo a sale) and -1
     * for the reversal of a voided sale.
     */
    public val transactions: Int = 1,
) {
    init {
        require(key.isNotBlank()) { "Sales entry key must not be blank" }
        require(transactions >= -1) { "An entry can take back at most one transaction, but was $transactions" }
    }
}

/**
 * The record of what the seller has sold where, which economic nexus is tested against.
 *
 * Production implementations are fed from committed transactions or the audit log; [InMemorySalesActivityLedger] is
 * the reference implementation.
 */
public interface SalesActivityLedger {
    /**
     * Records [entry]. Returns true if it was new and false if an identical entry with the same key was already
     * recorded.
     *
     * @throws IllegalArgumentException if the key was recorded before with different content, or the entry cannot be
     *   recorded by this ledger (for example because of its currency).
     */
    public fun record(entry: SalesEntry): Boolean

    /**
     * Activity in [jurisdiction] over the twelve months ending on [asOf]: entries dated after `asOf` minus one year
     * and up to and including `asOf`. Called before the sale being quoted is recorded, so it measures *prior* sales.
     */
    public fun trailingTwelveMonths(jurisdiction: Jurisdiction, asOf: LocalDate): SalesActivity
}

/**
 * A thread-safe in-memory [SalesActivityLedger] for one currency.
 *
 * Thresholds are stated in one currency (US states use USD), so mixing currencies in one ledger would force a
 * conversion this engine deliberately does not do; an entry in another currency is rejected instead.
 */
public class InMemorySalesActivityLedger(
    /** The currency of every entry and of the reported sales. */
    public val currency: Currency,
) : SalesActivityLedger {
    private val entries = ConcurrentHashMap<String, SalesEntry>()

    override fun record(entry: SalesEntry): Boolean {
        require(entry.amount.currency == currency) {
            "Ledger is in ${currency.currencyCode}, but entry ${entry.key} is in ${entry.amount.currency.currencyCode}"
        }
        val existing = entries.putIfAbsent(entry.key, entry)
        require(existing == null || existing == entry) {
            "Entry ${entry.key} was already recorded with different content"
        }
        return existing == null
    }

    override fun trailingTwelveMonths(jurisdiction: Jurisdiction, asOf: LocalDate): SalesActivity {
        val key = jurisdiction.key()
        val windowStart = asOf.minusYears(1)
        val inWindow = entries.values.filter {
            it.jurisdiction.key() == key && it.date.isAfter(windowStart) && !it.date.isAfter(asOf)
        }
        return SalesActivity(inWindow.map { it.amount }.sum(currency), inWindow.sumOf { it.transactions })
    }
}
