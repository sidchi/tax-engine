package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.sum
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import java.time.Instant
import java.time.LocalDate
import java.util.Currency

/**
 * Where a [SubscriptionChange] is in its life.
 *
 * ```
 * QUOTED ──commit──► APPLYING ──► COMMITTED
 *    └────abandon──► ABANDONED
 * ```
 */
public enum class ChangeStatus {
    /** The new charge is quoted and the credits are planned; nothing has been issued. */
    QUOTED,

    /** Commit has started and can only go forward: calling it again finishes the remaining steps. */
    APPLYING,

    /** The charge is committed and the credits are issued. */
    COMMITTED,

    /** The change did not happen, e.g. the upgrade payment failed. */
    ABANDONED,
    ;

    /** True while the change still holds up other changes to its subscription. */
    public val isOpen: Boolean get() = this == QUOTED || this == APPLYING
}

/** One earlier charge that a change replaces, and how much of it to credit back (possibly nothing). */
public data class ChangeLine(
    /** The transaction that made the earlier charge. */
    public val transactionId: TransactionId,
    /** The line within it. */
    public val lineId: LineId,
    /** The unused amount to credit, in the terms the line was priced in. */
    public val credit: Money,
) {
    init {
        require(!credit.isNegative) { "A credit cannot be negative, but was $credit" }
    }
}

/** What a [ChangeRequest] will do, worked out by [SubscriptionPlanner] and not yet stored anywhere. */
public data class ChangePlan(
    /** The day the replaced charges stop standing. */
    public val effectiveDate: LocalDate,
    /** The earlier charges being replaced. */
    public val lines: List<ChangeLine>,
    /** The new charge to quote, or null when the change only ends items. */
    public val charge: TaxRequest?,
    /** The days the new charge pays for. */
    public val chargeService: ServicePeriod,
)

/**
 * A stored change. Its credits are only *planned* until it is committed, so a failed upgrade payment leaves no credit
 * memo behind.
 */
public data class SubscriptionChange(
    /** The subscription. */
    public val subscriptionId: SubscriptionId,
    /** The billing system's change id, unique per subscription. */
    public val changeId: ChangeId,
    /** Fingerprint of the [ChangeRequest], to detect an id reused for a different change. */
    public val fingerprint: Fingerprint,
    /** Where the change is in its life. */
    public val status: ChangeStatus,
    /** The day the replaced charges stop standing. */
    public val effectiveDate: LocalDate,
    /** Currency of the subscription. */
    public val currency: Currency,
    /** The transaction quoted for the new charge, if there is one. */
    public val chargeTransactionId: TransactionId?,
    /** The earlier charges being replaced. */
    public val lines: List<ChangeLine>,
) {
    /** The key every credit of this change is issued under; unique within each credited transaction. */
    public val refundKey: IdempotencyKey get() = IdempotencyKey("change:$subscriptionId:$changeId")

    /** The transactions that have something to credit. */
    public val creditedTransactions: List<TransactionId>
        get() = lines.filter { !it.credit.isZero }.map { it.transactionId }.distinct()

    /**
     * The refund still to be issued against [transaction], or null if there is none: already issued, nothing planned,
     * or nothing refundable. Amounts are capped at what is still refundable, so a goodwill refund or a void that
     * happened after the change was quoted reduces the credit instead of making the commit fail forever.
     */
    public fun pendingRefund(transaction: TaxTransaction): RefundRequest.Lines? {
        val refundable = transaction.status.canTransitionTo(TransactionStatus.PARTIALLY_REFUNDED)
        if (!refundable || transaction.refund(refundKey) != null) return null
        val refunds = lines
            .filter { it.transactionId == transaction.id }
            .mapNotNull { line ->
                val left = transaction.refundableAmount(line.lineId) ?: return@mapNotNull null
                val amount = minOf(line.credit, left)
                if (amount.isZero) null else LineRefund(line.lineId, amount)
            }
        return if (refunds.isEmpty()) null else RefundRequest.Lines(refunds)
    }

    /**
     * The tax credit on [transaction]: the one issued, or else a preview of what committing would issue. The preview
     * runs the real refund calculation without saving it, so the quoted amount and the credit memo cannot differ.
     */
    public fun creditOn(transaction: TaxTransaction, now: Instant): TaxQuote? {
        val after = pendingRefund(transaction)?.let { transaction.refund(refundKey, it, now) } ?: transaction
        return after.refund(refundKey)?.credit
    }
}

/** What a change costs: the new charge, the credits against earlier invoices, and the difference. */
public data class ChangeQuote(
    /** The stored change. */
    public val change: SubscriptionChange,
    /** The transaction for the new charge, if any. */
    public val charge: TaxTransaction?,
    /** Tax credits per earlier transaction; empty for an abandoned change. */
    public val credits: Map<TransactionId, TaxQuote>,
) {
    /**
     * New charge minus credits, tax included. Positive is collected from the customer; negative (a downgrade) is owed
     * back, as money or account credit. Zero for an abandoned change.
     */
    public val netDue: Money
        get() {
            val zero = Money.zero(change.currency)
            if (change.status == ChangeStatus.ABANDONED) return zero
            val charged = charge?.quote?.grandTotal ?: zero
            return charged - credits.values.map { it.grandTotal }.sum(change.currency)
        }
}
