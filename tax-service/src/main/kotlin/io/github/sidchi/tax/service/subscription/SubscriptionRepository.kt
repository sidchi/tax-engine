package io.github.sidchi.tax.service.subscription

import io.github.sidchi.tax.subscription.ChangeId
import io.github.sidchi.tax.subscription.ChangeStatus
import io.github.sidchi.tax.subscription.SubscriptionChange
import io.github.sidchi.tax.subscription.SubscriptionCharge
import io.github.sidchi.tax.subscription.SubscriptionId

/** A subscription's charges as read at one [revision]; writes planned from it apply only if it is still current. */
data class SubscriptionLedger(
    val subscriptionId: SubscriptionId,
    val revision: Long,
    val charges: List<SubscriptionCharge>,
    /** The change in flight, if any. */
    val openChangeId: ChangeId?,
)

/**
 * Storage for subscription charges and changes.
 *
 * [record] and [open] are guarded by the ledger revision: they throw
 * [org.springframework.dao.OptimisticLockingFailureException] if anything was written since the ledger was read, and
 * the caller plans again from fresh state. No lock is held while the provider is called.
 */
interface SubscriptionRepository {
    /** The ledger of [subscriptionId]; empty, at revision 0, for a subscription never seen. */
    fun ledger(subscriptionId: SubscriptionId): SubscriptionLedger

    /** The change, or null. */
    fun findChange(subscriptionId: SubscriptionId, changeId: ChangeId): SubscriptionChange?

    /** Adds the charges of an invoice to [ledger]. */
    fun record(ledger: SubscriptionLedger, charges: List<SubscriptionCharge>)

    /** Stores a newly quoted [change] together with the charges of its new transaction. */
    fun open(ledger: SubscriptionLedger, change: SubscriptionChange, charges: List<SubscriptionCharge>)

    /** Moves [change] from [from] to [to]; false if it is no longer in [from]. */
    fun move(change: SubscriptionChange, from: ChangeStatus, to: ChangeStatus): Boolean

    /** Marks the charges [change] replaces as superseded and the change as committed, atomically. */
    fun complete(change: SubscriptionChange)
}
