package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TaxRefund
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionStatus

/**
 * Derives ledger entries from the state changes persistence is about to make, the same way
 * [io.github.sidchi.tax.audit.AuditEvents] derives the audit trail: no service method has to remember to do it.
 *
 * Sales are counted gross (every line, exempt or not) and net of tax. All entries carry the sale's tax point date, so
 * a refund or void leaves the trailing window together with the sale it corrects. Keys are derived from the
 * transaction, which makes a replay a no-op.
 *
 * A transaction without a [TaxTransaction.nexus] assessment has no known destination and yields no entries.
 */
public object SalesEntries {
    /** Entries for a transaction being stored for the first time. */
    public fun onInsert(transaction: TaxTransaction): List<SalesEntry> =
        if (transaction.status.isCommitted) {
            sale(transaction) + refunds(transaction, transaction.refunds)
        } else {
            emptyList()
        }

    /**
     * Entries for saving [transaction] over a stored one that was in [previousStatus] and already had all of its
     * refunds except [newRefunds].
     */
    public fun onUpdate(
        previousStatus: TransactionStatus,
        transaction: TaxTransaction,
        newRefunds: List<TaxRefund>,
    ): List<SalesEntry> = when {
        !previousStatus.isCommitted && transaction.status.isCommitted ->
            sale(transaction) + refunds(transaction, newRefunds)
        previousStatus.isCommitted && transaction.status == TransactionStatus.VOIDED -> reversal(transaction)
        else -> refunds(transaction, newRefunds)
    }

    private fun sale(transaction: TaxTransaction) =
        entries(transaction, "sale", transaction.quote.subtotal, transactions = 1)

    /** A voided commit never happened: both the amount and the count are taken back. */
    private fun reversal(transaction: TaxTransaction) =
        entries(transaction, "void", negate(transaction.quote.subtotal), transactions = -1)

    /** A refund reduces sales but does not undo the sale, so the count stays. */
    private fun refunds(transaction: TaxTransaction, refunds: List<TaxRefund>) = refunds.flatMap {
        entries(transaction, "refund-${it.sequence}", negate(it.credit.subtotal), transactions = 0)
    }

    private fun entries(transaction: TaxTransaction, kind: String, amount: Money, transactions: Int): List<SalesEntry> =
        transaction.nexus?.destination?.jurisdictions.orEmpty().map {
            val key = "${transaction.id.value}:$kind:${it.code}"
            SalesEntry(key, it, transaction.transactionDate, amount, transactions)
        }

    private fun negate(money: Money) = Money(money.amount.negate(), money.currency)
}
