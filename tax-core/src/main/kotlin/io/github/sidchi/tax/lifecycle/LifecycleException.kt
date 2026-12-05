package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.domain.LineId

/**
 * Why a lifecycle operation was refused. Sealed so the HTTP layer can map every case to a status code exhaustively.
 * Messages carry ids, statuses and amounts only, never addresses, so they are safe to log.
 */
public sealed class LifecycleException(message: String) : RuntimeException(message) {
    /** No transaction has [id]. */
    public class NotFound(
        /** The id that was looked up. */
        public val id: TransactionId,
    ) : LifecycleException("No tax transaction $id")

    /** [action] is not allowed in the current [status], e.g. refunding a quote that was never committed. */
    public class IllegalTransition(
        /** The transaction. */
        public val id: TransactionId,
        /** Its current status. */
        public val status: TransactionStatus,
        /** What was attempted, e.g. `refund`. */
        public val action: String,
    ) : LifecycleException("Cannot $action tax transaction $id while it is $status")

    /**
     * [key] was already used for a different request. Retrying with the same key must send the same request; a new
     * request needs a new key.
     */
    public class IdempotencyConflict(
        /** The reused key. */
        public val key: IdempotencyKey,
    ) : LifecycleException("Idempotency key '$key' was already used for a different request")

    /** A refund names a line, or an amount, that the original transaction cannot cover. */
    public class InvalidRefund(
        /** The transaction. */
        public val id: TransactionId,
        /** The offending line, when the problem is specific to one. */
        public val lineId: LineId?,
        /** What is wrong, safe to log. */
        public val reason: String,
    ) : LifecycleException("Invalid refund for tax transaction $id${lineId?.let { " line $it" } ?: ""}: $reason")
}
