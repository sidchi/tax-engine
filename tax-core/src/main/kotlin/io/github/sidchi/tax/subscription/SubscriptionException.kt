package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.lifecycle.TransactionId

/**
 * Why a subscription operation was refused. Every case fails closed: when the ledger and the request disagree, the
 * engine stops rather than guessing, because the guess would either bill an item twice or leave tax uncharged.
 * Messages carry ids and dates only, never addresses.
 */
public sealed class SubscriptionException(message: String) : RuntimeException(message) {
    /** The item is already charged for some of the days being billed. */
    public class AlreadyBilled(
        /** The subscription. */
        public val subscriptionId: SubscriptionId,
        /** The item. */
        public val lineId: LineId,
        /** The transaction that already charges it. */
        public val transactionId: TransactionId,
    ) : SubscriptionException("Item $lineId of $subscriptionId is already billed by transaction $transactionId")

    /** There is no charge to change: the period, or the item in it, was never billed. */
    public class NotBilled(
        /** The subscription. */
        public val subscriptionId: SubscriptionId,
        /** The item, or null when nothing at all covers the day. */
        public val lineId: LineId?,
    ) : SubscriptionException(
        "Nothing billed to change for ${lineId?.let { "item $it of " } ?: ""}$subscriptionId on that day",
    )

    /** A charge affected by the change is still only quoted; commit or void it first. */
    public class PendingCharge(
        /** The unpaid transaction. */
        public val transactionId: TransactionId,
    ) : SubscriptionException("Transaction $transactionId is still quoted; commit or void it before changing it")

    /**
     * The item is also billed from a later date, e.g. a renewal invoiced in advance or a change that took effect
     * afterwards. Void or credit that first, so the change cannot leave a stale charge behind.
     */
    public class BilledAhead(
        /** The later transaction. */
        public val transactionId: TransactionId,
    ) : SubscriptionException("Transaction $transactionId bills a later date than the change")

    /** An address correction names a transaction that has no standing, refundable charge on this subscription. */
    public class NothingToCorrect(
        /** The transaction named. */
        public val transactionId: TransactionId,
    ) : SubscriptionException("Transaction $transactionId has nothing left to correct on this subscription")

    /**
     * The request disagrees with what was billed: another currency or pricing mode, or a billing period that ends on a
     * different day. Credits and charges could not be netted against each other.
     */
    public class Mismatch(
        /** The transaction that disagrees. */
        public val transactionId: TransactionId,
        /** What differs. */
        public val reason: String,
    ) : SubscriptionException("Request does not match transaction $transactionId: $reason")

    /** Another change to the subscription is open; commit or abandon it first. */
    public class ChangeInProgress(
        /** The subscription. */
        public val subscriptionId: SubscriptionId,
        /** The open change. */
        public val openChangeId: ChangeId,
    ) : SubscriptionException("Change $openChangeId of $subscriptionId is still open")

    /** [changeId] was already used for a different change. */
    public class ChangeConflict(
        /** The reused id. */
        public val changeId: ChangeId,
    ) : SubscriptionException("Change id $changeId was already used for a different change")

    /** No change has this id. */
    public class ChangeNotFound(
        /** The id looked up. */
        public val changeId: ChangeId,
    ) : SubscriptionException("No subscription change $changeId")

    /** The change can no longer be committed or abandoned. */
    public class ChangeClosed(
        /** The change. */
        public val changeId: ChangeId,
        /** Why. */
        public val reason: String,
    ) : SubscriptionException("Change $changeId cannot proceed: $reason")
}
