package io.github.sidchi.tax.audit

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.provider.ProviderId
import java.time.Instant

/** What happened to a tax transaction. */
public enum class AuditEventType {
    /** The transaction was calculated and stored. */
    QUOTED,

    /** The quote became final and reportable. */
    COMMITTED,

    /** The transaction was cancelled; nothing is reportable. */
    VOIDED,

    /** Tax was credited back. */
    REFUNDED,
}

/**
 * A fact about one transaction, before the audit chain links it to its predecessor.
 *
 * Drafts carry identifiers, statuses and amounts only: never addresses, names or request bodies, so the audit log
 * can be read, exported and retained without becoming a second copy of customer data.
 */
public data class AuditEventDraft(
    /** The transaction the event belongs to. */
    public val transactionId: TransactionId,
    /** What happened. */
    public val type: AuditEventType,
    /** The status before the event; null for the event that creates the transaction. */
    public val statusFrom: TransactionStatus?,
    /** The status after the event. */
    public val statusTo: TransactionStatus,
    /** The provider that calculated the transaction's tax. */
    public val providerId: ProviderId,
    /** The tax the event concerns: the quote's total, or for a refund the amount credited. */
    public val tax: Money,
    /** True when the quote was an estimate from cached rates rather than the provider's answer. */
    public val estimated: Boolean,
    /** For a refund, its sequence number on the transaction. */
    public val refundSequence: Int?,
    /** For a refund, the key it was requested with. */
    public val idempotencyKey: IdempotencyKey?,
    /** When it happened, by the engine's clock. */
    public val occurredAt: Instant,
)

/** SHA-256 digest, 64 lower-case hex characters, linking one audit event to the one before it. */
@JvmInline
public value class AuditHash(
    /** The digest as hex. */
    public val hex: String,
) {
    init {
        require(HEX.matches(hex)) { "An audit hash is 64 lower-case hex characters, but was '$hex'" }
    }

    /** The hex digest. */
    override fun toString(): String = hex

    /** Constants. */
    public companion object {
        private val HEX = Regex("[0-9a-f]{64}")
    }
}

/**
 * One entry of a transaction's audit trail: an [AuditEventDraft] numbered within its transaction and sealed into a
 * hash chain by [AuditChain]. Events are only ever appended; [previousHash] and [hash] make any later change to an
 * earlier event detectable.
 */
public data class AuditEvent(
    /** What happened. */
    public val draft: AuditEventDraft,
    /** 1 for the first event on a transaction, 2 for the next, and so on. */
    public val eventNo: Int,
    /** The [hash] of the previous event, or [AuditChain.GENESIS] for the first. */
    public val previousHash: AuditHash,
    /** Digest over [previousHash], [eventNo] and every field of [draft]. */
    public val hash: AuditHash,
) {
    init {
        require(eventNo >= 1) { "Event numbers start at 1, but was $eventNo" }
    }
}
