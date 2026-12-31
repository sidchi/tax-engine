package io.github.sidchi.tax.service.subscription

import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.github.sidchi.tax.subscription.ChangeId
import io.github.sidchi.tax.subscription.ChangeQuote
import io.github.sidchi.tax.subscription.ChangeStatus
import io.github.sidchi.tax.subscription.SubscriptionChange
import io.github.sidchi.tax.subscription.SubscriptionException
import io.github.sidchi.tax.subscription.SubscriptionId
import org.springframework.stereotype.Service
import java.time.Clock

/**
 * Finishes a quoted change: [commit] once the customer has paid (or is owed), [abandon] if it falls through.
 *
 * A commit touches several transactions, so it is not one database transaction. Instead it first claims the change
 * (`QUOTED → APPLYING`, which shuts out [abandon]) and then runs steps that are each idempotent: commit the new
 * charge, issue each credit under the change's refund key, mark the replaced charges. A crash anywhere in between is
 * repaired by calling [commit] again.
 */
@Service
class SubscriptionChangeService(
    private val transactions: TransactionService,
    private val repository: SubscriptionRepository,
    private val clock: Clock,
) {
    /**
     * The change as it stands now, with its charge and credits.
     *
     * @throws SubscriptionException.ChangeNotFound if the subscription has no change with this id.
     */
    fun find(subscriptionId: SubscriptionId, changeId: ChangeId): ChangeQuote =
        describe(load(subscriptionId, changeId))

    /**
     * Commits the new charge and issues the credits.
     *
     * @throws SubscriptionException.ChangeClosed if the change was abandoned or its charge was voided.
     */
    fun commit(subscriptionId: SubscriptionId, changeId: ChangeId): ChangeQuote {
        val change = load(subscriptionId, changeId)
        if (change.status == ChangeStatus.COMMITTED) return describe(change)
        claim(change)
        change.chargeTransactionId?.let(transactions::commit)
        change.creditedTransactions.forEach { id ->
            change.pendingRefund(transactions.find(id))?.let { transactions.refund(id, change.refundKey, it) }
        }
        repository.complete(change)
        return describe(load(subscriptionId, changeId))
    }

    /**
     * Drops a quoted change: voids its charge and leaves the earlier invoices as they were.
     *
     * A commit that has started can only be abandoned if it can never finish: the charge was voided and no credit
     * was issued yet.
     *
     * @throws SubscriptionException.ChangeClosed if the change is committed, or a commit is under way.
     */
    fun abandon(subscriptionId: SubscriptionId, changeId: ChangeId): ChangeQuote {
        var change = load(subscriptionId, changeId)
        if (change.status == ChangeStatus.QUOTED || cannotFinish(change)) {
            repository.move(change, change.status, ChangeStatus.ABANDONED)
            change = load(subscriptionId, changeId)
        }
        if (change.status != ChangeStatus.ABANDONED) {
            throw SubscriptionException.ChangeClosed(changeId, "it is ${change.status}")
        }
        // Also on a replay, in case the first attempt stopped before voiding.
        change.chargeTransactionId?.let(transactions::void)
        return describe(change)
    }

    /** The charge and the credits of [change], issued ones as recorded and the rest previewed. */
    fun describe(change: SubscriptionChange): ChangeQuote {
        val now = clock.instant()
        val credits = if (change.status == ChangeStatus.ABANDONED) {
            emptyMap()
        } else {
            change.creditedTransactions
                .mapNotNull { id -> change.creditOn(transactions.find(id), now)?.let { id to it } }
                .toMap()
        }
        return ChangeQuote(change, change.chargeTransactionId?.let(transactions::find), credits)
    }

    private fun cannotFinish(change: SubscriptionChange): Boolean =
        change.status == ChangeStatus.APPLYING &&
            change.chargeTransactionId?.let(transactions::find)?.status == TransactionStatus.VOIDED &&
            change.creditedTransactions.none { transactions.find(it).refund(change.refundKey) != null }

    /** Moves a quoted change to APPLYING; a change already APPLYING is a commit being resumed. */
    private fun claim(change: SubscriptionChange) {
        if (change.status == ChangeStatus.QUOTED) {
            val charge = change.chargeTransactionId?.let(transactions::find)
            if (charge?.status == TransactionStatus.VOIDED) {
                throw SubscriptionException.ChangeClosed(change.changeId, "its charge was voided; abandon it")
            }
            repository.move(change, ChangeStatus.QUOTED, ChangeStatus.APPLYING)
        }
        val status = load(change.subscriptionId, change.changeId).status
        if (status == ChangeStatus.ABANDONED) {
            throw SubscriptionException.ChangeClosed(change.changeId, "it was abandoned")
        }
    }

    private fun load(subscriptionId: SubscriptionId, changeId: ChangeId): SubscriptionChange =
        repository.findChange(subscriptionId, changeId) ?: throw SubscriptionException.ChangeNotFound(changeId)
}
