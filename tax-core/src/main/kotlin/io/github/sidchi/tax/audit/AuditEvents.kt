package io.github.sidchi.tax.audit

import io.github.sidchi.tax.lifecycle.TaxRefund
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionStatus
import java.time.Instant

/**
 * Derives audit events from the state changes persistence is about to make.
 *
 * Deriving them from the stored transition (rather than asking each service method to remember to log) means every
 * writer is covered, including ones added later, and the log can never disagree with the data it describes: the
 * repository saves both in one database transaction.
 */
public object AuditEvents {
    /**
     * Events for a transaction being stored for the first time: always a [AuditEventType.QUOTED], then whatever
     * brought it to its current state. The engine only inserts quotes, so for it that is the single QUOTED event;
     * the rest keeps the trail truthful for a transaction that is imported or rebuilt in a later state.
     */
    public fun onInsert(transaction: TaxTransaction): List<AuditEventDraft> {
        val quoted = draft(transaction, AuditEventType.QUOTED, null, TransactionStatus.QUOTED, transaction.createdAt)
        val settled = when {
            transaction.status == TransactionStatus.VOIDED ->
                listOf(statusChange(transaction, AuditEventType.VOIDED, TransactionStatus.QUOTED))
            transaction.status.isCommitted ->
                listOf(statusChange(transaction, AuditEventType.COMMITTED, TransactionStatus.QUOTED))
            else -> emptyList()
        }
        return listOf(quoted) + settled + refundEvents(transaction, TransactionStatus.COMMITTED, transaction.refunds)
    }

    /**
     * Events for saving [transaction] over a stored one that was in [previousStatus] and already had all of its
     * refunds except [newRefunds].
     */
    public fun onUpdate(
        previousStatus: TransactionStatus,
        transaction: TaxTransaction,
        newRefunds: List<TaxRefund>,
    ): List<AuditEventDraft> = when {
        newRefunds.isNotEmpty() -> refundEvents(transaction, previousStatus, newRefunds)
        previousStatus == transaction.status -> emptyList()
        transaction.status == TransactionStatus.VOIDED ->
            listOf(statusChange(transaction, AuditEventType.VOIDED, previousStatus))
        transaction.status == TransactionStatus.COMMITTED ->
            listOf(statusChange(transaction, AuditEventType.COMMITTED, previousStatus))
        else -> throw IllegalArgumentException(
            "Transaction ${transaction.id} went from $previousStatus to ${transaction.status} without a refund",
        )
    }

    /** A commit or void: from [from] (QUOTED when the transaction is being inserted already settled) to the status. */
    private fun statusChange(
        transaction: TaxTransaction,
        type: AuditEventType,
        from: TransactionStatus,
    ): AuditEventDraft = draft(transaction, type, from, type.settledStatus(), transaction.updatedAt)

    /**
     * One event per refund. The first leaves [previousStatus], the last arrives at the transaction's status, and any
     * in between pass through PARTIALLY_REFUNDED, so a replay of the trail walks the state machine.
     */
    private fun refundEvents(
        transaction: TaxTransaction,
        previousStatus: TransactionStatus,
        refunds: List<TaxRefund>,
    ): List<AuditEventDraft> = refunds.mapIndexed { index, refund ->
        val from = if (index == 0) previousStatus else TransactionStatus.PARTIALLY_REFUNDED
        val to = if (index == refunds.lastIndex) transaction.status else TransactionStatus.PARTIALLY_REFUNDED
        draft(transaction, AuditEventType.REFUNDED, from, to, refund.createdAt, refund)
    }

    private fun AuditEventType.settledStatus(): TransactionStatus = when (this) {
        AuditEventType.COMMITTED -> TransactionStatus.COMMITTED
        AuditEventType.VOIDED -> TransactionStatus.VOIDED
        else -> throw IllegalArgumentException("$this is not a commit or a void")
    }

    @Suppress("LongParameterList") // one parameter per varying field of the draft; always called positionally
    private fun draft(
        transaction: TaxTransaction,
        type: AuditEventType,
        from: TransactionStatus?,
        to: TransactionStatus,
        at: Instant,
        refund: TaxRefund? = null,
    ): AuditEventDraft = AuditEventDraft(
        transactionId = transaction.id,
        type = type,
        statusFrom = from,
        statusTo = to,
        providerId = transaction.providerId,
        tax = refund?.credit?.totalTax ?: transaction.quote.totalTax,
        estimated = transaction.quote.estimated,
        refundSequence = refund?.sequence,
        idempotencyKey = refund?.idempotencyKey,
        occurredAt = at,
    )
}
