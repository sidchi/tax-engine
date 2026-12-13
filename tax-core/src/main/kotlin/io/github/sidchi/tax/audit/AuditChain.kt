package io.github.sidchi.tax.audit

import io.github.sidchi.tax.lifecycle.appendField
import io.github.sidchi.tax.lifecycle.canonical
import io.github.sidchi.tax.lifecycle.sha256Hex
import java.time.temporal.ChronoUnit

/** The outcome of checking a transaction's audit trail. */
public sealed interface ChainVerification {
    /** Every event is numbered in order and hashes to what was recorded, linked to its predecessor. */
    public data object Intact : ChainVerification

    /** The trail was altered, truncated at the front, or has a gap; [eventNo] is the first event that fails. */
    public data class Broken(
        /** The first event that does not verify. */
        public val eventNo: Int,
        /** What is wrong, safe to log. */
        public val reason: String,
    ) : ChainVerification
}

/**
 * Links audit events into a per-transaction hash chain, so the trail is tamper-evident as well as append-only.
 *
 * The database refuses `UPDATE` and `DELETE` on audit rows, which stops accidents and casual edits. It cannot stop
 * someone with the owner's credentials from disabling that, so every event also commits to its predecessor: change
 * or remove an event in the middle and the next event's [AuditEvent.previousHash] no longer matches. Verification
 * recomputes the chain from the stored fields; the head hash can be copied somewhere the database owner cannot
 * write to (a log stream, a WORM bucket) to also catch a truncated tail.
 */
public object AuditChain {
    /** The "previous hash" of the first event on every transaction. */
    public val GENESIS: AuditHash = AuditHash("0".repeat(HASH_LENGTH))

    private const val HASH_LENGTH = 64

    /** Numbers [draft] as event [eventNo] and seals it after the event whose hash is [previous]. */
    public fun seal(draft: AuditEventDraft, eventNo: Int, previous: AuditHash): AuditEvent =
        AuditEvent(draft, eventNo, previous, hashOf(draft, eventNo, previous))

    /** Checks [events], which must be one transaction's whole trail in order, from its first event. */
    public fun verify(events: List<AuditEvent>): ChainVerification {
        var previous = GENESIS
        events.forEachIndexed { index, event ->
            val expectedNo = index + 1
            val problem = when {
                event.eventNo != expectedNo -> "expected event $expectedNo but found ${event.eventNo}"
                event.previousHash != previous -> "it does not follow the hash of event ${expectedNo - 1}"
                event.hash != hashOf(event.draft, event.eventNo, event.previousHash) ->
                    "its contents do not match its hash"
                event.draft.transactionId != events.first().draft.transactionId ->
                    "it belongs to a different transaction"
                else -> null
            }
            if (problem != null) return ChainVerification.Broken(event.eventNo, problem)
            previous = event.hash
        }
        return ChainVerification.Intact
    }

    /**
     * The text an event's hash is taken over. Every field is length-prefixed (see [appendField]), and times are cut
     * to microseconds because that is what PostgreSQL stores, so a reloaded event hashes exactly as it did when it
     * was written. Changing this encoding invalidates stored chains and needs a new `v` value.
     */
    internal fun canonicalText(draft: AuditEventDraft, eventNo: Int, previous: AuditHash): String = buildString {
        appendField("v", "1")
        appendField("prev", previous.hex)
        appendField("no", eventNo.toString())
        appendField("tx", draft.transactionId.toString())
        appendField("type", draft.type.name)
        appendField("from", draft.statusFrom?.name)
        appendField("to", draft.statusTo.name)
        appendField("provider", draft.providerId.value)
        appendField("tax", draft.tax.canonical())
        appendField("estimated", draft.estimated.toString())
        appendField("refund", draft.refundSequence?.toString())
        appendField("key", draft.idempotencyKey?.value)
        appendField("at", draft.occurredAt.truncatedTo(ChronoUnit.MICROS).toString())
    }

    private fun hashOf(draft: AuditEventDraft, eventNo: Int, previous: AuditHash): AuditHash =
        AuditHash(sha256Hex(canonicalText(draft, eventNo, previous)))
}
