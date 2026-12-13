package io.github.sidchi.tax.service.audit

import io.github.sidchi.tax.audit.AuditChain
import io.github.sidchi.tax.audit.AuditEvent
import io.github.sidchi.tax.audit.AuditEventDraft
import io.github.sidchi.tax.audit.AuditEventType
import io.github.sidchi.tax.audit.AuditHash
import io.github.sidchi.tax.audit.ChainVerification
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.provider.ProviderId
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Currency
import java.util.UUID

/**
 * The audit log on PostgreSQL: append-only, hash-chained per transaction (see [AuditChain]).
 *
 * [append] is only callable inside the transaction that makes the change being audited
 * ([Propagation.MANDATORY]), which is what lets the log promise it never misses a change and never records one that
 * was rolled back. Within a transaction, two writers cannot interleave events: both take the transaction row's lock
 * (the version-guarded header update) before they get here.
 */
@Repository
class JdbcAuditLog(
    private val jdbc: JdbcClient,
) {
    /** Seals [drafts] onto the end of their transactions' trails and stores them, in order. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun append(drafts: List<AuditEventDraft>) {
        drafts.groupBy { it.transactionId }.forEach { (id, group) ->
            val head = head(id)
            var eventNo = head?.eventNo ?: 0
            var previous = head?.hash ?: AuditChain.GENESIS
            group.forEach { draft ->
                eventNo++
                val event = AuditChain.seal(draft, eventNo, previous)
                insert(event)
                previous = event.hash
            }
        }
    }

    /** The whole trail of [id], oldest first; empty for a transaction that has had no audited change. */
    @Transactional(readOnly = true)
    fun trail(id: TransactionId): List<AuditEvent> =
        jdbc.sql(SELECT_TRAIL).param("id", id.value).query(eventMapper).list()

    /** Recomputes [id]'s hash chain from what is stored. */
    @Transactional(readOnly = true)
    fun verify(id: TransactionId): ChainVerification = AuditChain.verify(trail(id))

    private fun head(id: TransactionId): Head? =
        jdbc.sql(SELECT_HEAD).param("id", id.value).query(headMapper).optional().orElse(null)

    private fun insert(event: AuditEvent) {
        val draft = event.draft
        jdbc.sql(INSERT_EVENT)
            .params(
                mapOf(
                    "id" to draft.transactionId.value,
                    "eventNo" to event.eventNo,
                    "type" to draft.type.name,
                    "from" to draft.statusFrom?.name,
                    "to" to draft.statusTo.name,
                    "provider" to draft.providerId.value,
                    "currency" to draft.tax.currency.currencyCode,
                    "tax" to draft.tax.amount,
                    "estimated" to draft.estimated,
                    "refundSequence" to draft.refundSequence,
                    "key" to draft.idempotencyKey?.value,
                    "occurredAt" to draft.occurredAt.atOffset(ZoneOffset.UTC),
                    "previousHash" to event.previousHash.hex,
                    "hash" to event.hash.hex,
                ),
            )
            .update()
    }

    private class Head(val eventNo: Int, val hash: AuditHash)

    private companion object {
        const val SELECT_TRAIL = """
            SELECT transaction_id, event_no, event_type, status_from, status_to, provider_id, currency, tax, estimated,
                   refund_sequence, idempotency_key, occurred_at, previous_hash, hash
            FROM tax_audit_event WHERE transaction_id = :id ORDER BY event_no"""

        const val SELECT_HEAD =
            "SELECT event_no, hash FROM tax_audit_event WHERE transaction_id = :id ORDER BY event_no DESC LIMIT 1"

        const val INSERT_EVENT = """
            INSERT INTO tax_audit_event (transaction_id, event_no, event_type, status_from, status_to, provider_id,
                                         currency, tax, estimated, refund_sequence, idempotency_key, occurred_at,
                                         previous_hash, hash)
            VALUES (:id, :eventNo, :type, :from, :to, :provider, :currency, :tax, :estimated, :refundSequence, :key,
                    :occurredAt, :previousHash, :hash)"""

        val headMapper = RowMapper { rs, _ -> Head(rs.getInt("event_no"), AuditHash(rs.getString("hash"))) }

        val eventMapper = RowMapper { rs, _ ->
            val currency = Currency.getInstance(rs.getString("currency"))
            AuditEvent(
                draft = AuditEventDraft(
                    transactionId = TransactionId(rs.getObject("transaction_id", UUID::class.java)),
                    type = AuditEventType.valueOf(rs.getString("event_type")),
                    statusFrom = rs.getString("status_from")?.let { TransactionStatus.valueOf(it) },
                    statusTo = TransactionStatus.valueOf(rs.getString("status_to")),
                    providerId = ProviderId(rs.getString("provider_id")),
                    tax = Money(rs.getBigDecimal("tax"), currency),
                    estimated = rs.getBoolean("estimated"),
                    refundSequence = rs.nullableInt("refund_sequence"),
                    idempotencyKey = rs.getString("idempotency_key")?.let { IdempotencyKey(it) },
                    occurredAt = rs.instant("occurred_at"),
                ),
                eventNo = rs.getInt("event_no"),
                previousHash = AuditHash(rs.getString("previous_hash")),
                hash = AuditHash(rs.getString("hash")),
            )
        }

        fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

        fun ResultSet.nullableInt(column: String): Int? = getInt(column).takeUnless { wasNull() }
    }
}
