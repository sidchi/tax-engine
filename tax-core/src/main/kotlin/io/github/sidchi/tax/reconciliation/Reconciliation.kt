package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.sum
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.provider.ProviderId
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/**
 * How far apart the two sides' net tax for one transaction may be and still count as a match, in minor units of the
 * transaction's currency (cents for USD, none for JPY). Zero, the default, demands exact agreement; a small
 * tolerance is for providers that round differently from the engine on a handful of cents, and every use of it
 * should be a conscious choice.
 */
public data class Tolerance(
    /** Allowed absolute difference, in minor units. */
    public val minorUnits: Int = 0,
) {
    init {
        require(minorUnits >= 0) { "Tolerance must not be negative, but was $minorUnits" }
    }

    /** True when [difference] is small enough to ignore. */
    public fun allows(difference: Money): Boolean =
        difference.amount.abs() <= BigDecimal.ONE.movePointLeft(difference.minorUnits).multiply(BigDecimal(minorUnits))
}

/**
 * Compares the tax the engine committed with what the provider has on record.
 *
 * It is a pure function of its inputs, so the daily job, an ad-hoc re-run and a test all get the same answer.
 * Comparison is on *net* tax (committed minus refunds) per transaction, because that is what each side will report
 * for the period.
 */
public object Reconciliation {
    /**
     * Reconciles [transactions] (the engine's transactions with tax point date [taxDate]; only those of [providerId]
     * that count as committed are compared) against [records].
     */
    @Suppress("LongParameterList") // one parameter per input of the comparison; always called with named arguments
    public fun compare(
        providerId: ProviderId,
        taxDate: LocalDate,
        transactions: List<TaxTransaction>,
        records: List<ProviderRecord>,
        tolerance: Tolerance = Tolerance(),
        generatedAt: Instant,
    ): ReconciliationReport {
        val committed = transactions
            .filter { it.providerId == providerId && it.status.isCommitted }
            .sortedWith(compareBy({ it.createdAt }, { it.id.toString() }))
        val recordsById = records.groupBy { it.transactionId }
        val ours = committed.map { it.id }.toSet()

        val ourMismatches = committed.mapNotNull { classify(it, recordsById[it.id], tolerance) }
        val theirMismatches = recordsById.entries
            .filter { it.key !in ours }
            .sortedBy { it.key.toString() }
            .map { (id, found) ->
                val kind = when {
                    found.size > 1 -> MismatchKind.DUPLICATE_AT_PROVIDER
                    else -> MismatchKind.NOT_COMMITTED_LOCALLY
                }
                Mismatch(id, kind, committedTax = null, providerTax = found.first().netTax)
            }

        return ReconciliationReport(
            providerId = providerId,
            taxDate = taxDate,
            generatedAt = generatedAt,
            committedCount = committed.size,
            providerCount = records.size,
            matchedCount = committed.size - ourMismatches.size,
            mismatches = ourMismatches + theirMismatches,
            totals = totals(committed, records),
        )
    }

    private fun classify(transaction: TaxTransaction, found: List<ProviderRecord>?, tolerance: Tolerance): Mismatch? {
        val ours = transaction.netTax
        val theirs = found.orEmpty()
        val kind = when {
            theirs.isEmpty() -> MismatchKind.MISSING_AT_PROVIDER
            theirs.size > 1 -> MismatchKind.DUPLICATE_AT_PROVIDER
            else -> amountMismatch(ours, theirs.single().netTax, tolerance)
        }
        return kind?.let {
            Mismatch(transaction.id, it, ours, theirs.firstOrNull()?.netTax, transaction.quote.estimated)
        }
    }

    private fun amountMismatch(ours: Money, theirs: Money, tolerance: Tolerance): MismatchKind? = when {
        theirs.currency != ours.currency -> MismatchKind.CURRENCY_DIFFERS
        tolerance.allows(theirs - ours) -> null
        else -> MismatchKind.AMOUNT_DIFFERS
    }

    private fun totals(committed: List<TaxTransaction>, records: List<ProviderRecord>): List<CurrencyTotals> {
        val ours = committed.groupBy({ it.netTax.currency }, { it.netTax })
        val theirs = records.groupBy({ it.netTax.currency }, { it.netTax })
        return (ours.keys + theirs.keys).sortedBy { it.currencyCode }.map { currency ->
            CurrencyTotals(currency, ours[currency].orEmpty().sum(currency), theirs[currency].orEmpty().sum(currency))
        }
    }
}
