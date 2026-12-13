package io.github.sidchi.tax.service.audit

import io.github.sidchi.tax.audit.AuditChain
import io.github.sidchi.tax.audit.AuditEventType
import io.github.sidchi.tax.audit.AuditEvents
import io.github.sidchi.tax.audit.ChainVerification
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import io.github.sidchi.tax.service.Fixtures
import io.github.sidchi.tax.service.Fixtures.uniqueKey
import io.github.sidchi.tax.service.Fixtures.usd
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.github.sidchi.tax.service.lifecycle.JdbcTaxTransactionRepository
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import java.time.Clock
import java.time.Instant

/** The audit log against the real schema: what gets recorded, that it is atomic with the change, and that it holds. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class JdbcAuditLogTest(
    @Autowired private val audit: JdbcAuditLog,
    @Autowired private val repository: JdbcTaxTransactionRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: Clock,
) {
    private val provider = RuleTableProvider(SampleRuleTable.TABLE)
    private val created = Instant.parse("2026-01-15T10:00:00.123Z")
    private val later = Instant.parse("2026-01-15T11:00:00Z")
    private val seat = LineId("seat")

    private fun quoted(estimated: Boolean = false): TaxTransaction {
        val request = Fixtures.waRequest()
        return TaxTransaction.quoted(
            idempotencyKey = uniqueKey(),
            fingerprint = Fingerprint.of(request),
            providerId = provider.id,
            transactionDate = request.transactionDate,
            quote = provider.quote(request).copy(estimated = estimated),
            now = created,
        )
    }

    @Test
    fun `a new transaction has a one-event trail`() {
        val transaction = quoted()
        repository.insert(transaction)

        val trail = audit.trail(transaction.id)

        trail.size shouldBe 1
        trail.single().run {
            eventNo shouldBe 1
            previousHash shouldBe AuditChain.GENESIS
            draft.type shouldBe AuditEventType.QUOTED
            draft.statusFrom.shouldBeNull()
            draft.statusTo shouldBe TransactionStatus.QUOTED
            draft.tax shouldBe usd("12.12")
            draft.occurredAt shouldBe created
            draft.estimated shouldBe false
        }
        audit.verify(transaction.id) shouldBe ChainVerification.Intact
    }

    @Test
    fun `commit and refunds extend the trail with what was credited and under which key`() {
        val transaction = quoted(estimated = true)
        repository.insert(transaction)
        val committed = repository.update(transaction.commit(later))
        repository.update(
            committed.refund(IdempotencyKey("r1"), RefundRequest.Lines(listOf(LineRefund(seat, usd("50.00")))), later),
        )

        val trail = audit.trail(transaction.id)

        trail.map { it.draft.type } shouldBe listOf(
            AuditEventType.QUOTED,
            AuditEventType.COMMITTED,
            AuditEventType.REFUNDED,
        )
        trail.map { it.eventNo } shouldBe listOf(1, 2, 3)
        trail.zipWithNext().forEach { (before, after) -> after.previousHash shouldBe before.hash }
        trail.map { it.draft.statusTo } shouldBe listOf(
            TransactionStatus.QUOTED,
            TransactionStatus.COMMITTED,
            TransactionStatus.PARTIALLY_REFUNDED,
        )
        trail.all { it.draft.estimated } shouldBe true
        trail.last().draft.run {
            refundSequence shouldBe 1
            idempotencyKey shouldBe IdempotencyKey("r1")
            tax shouldBe usd("5.05")
            statusFrom shouldBe TransactionStatus.COMMITTED
        }
        audit.verify(transaction.id) shouldBe ChainVerification.Intact
    }

    @Test
    fun `several refunds saved in one update each get an event`() {
        val transaction = quoted()
        repository.insert(transaction)
        val committed = repository.update(transaction.commit(later))
        repository.update(
            committed
                .refund(IdempotencyKey("r1"), RefundRequest.Lines(listOf(LineRefund(seat, usd("50.00")))), later)
                .refund(IdempotencyKey("r2"), RefundRequest.Full, later),
        )

        val refunds = audit.trail(transaction.id).filter { it.draft.type == AuditEventType.REFUNDED }

        refunds.map { it.draft.refundSequence } shouldBe listOf(1, 2)
        refunds.map { it.draft.statusTo } shouldBe
            listOf(TransactionStatus.PARTIALLY_REFUNDED, TransactionStatus.REFUNDED)
        audit.verify(transaction.id) shouldBe ChainVerification.Intact
    }

    @Test
    fun `a void is recorded with the status it left`() {
        val transaction = quoted()
        repository.insert(transaction)
        repository.update(transaction.void(later))

        val voided = audit.trail(transaction.id).last().draft

        voided.type shouldBe AuditEventType.VOIDED
        voided.statusFrom shouldBe TransactionStatus.QUOTED
        voided.statusTo shouldBe TransactionStatus.VOIDED
    }

    @Test
    fun `a rejected stale update leaves no audit event`() {
        val transaction = quoted()
        repository.insert(transaction)
        repository.update(transaction.commit(later))

        shouldThrow<OptimisticLockingFailureException> { repository.update(transaction.void(later)) }

        audit.trail(transaction.id).map { it.draft.type } shouldBe
            listOf(AuditEventType.QUOTED, AuditEventType.COMMITTED)
    }

    @Test
    fun `a refused duplicate insert leaves no audit event`() {
        val first = quoted()
        repository.insert(first) shouldBe true
        val duplicate = quoted().copy(idempotencyKey = first.idempotencyKey)

        repository.insert(duplicate) shouldBe false

        audit.trail(duplicate.id).shouldBeEmpty()
        audit.trail(first.id).size shouldBe 1
    }

    @Test
    fun `an unknown transaction has an empty, intact trail`() {
        val unknown = TransactionId.random()

        audit.trail(unknown).shouldBeEmpty()
        audit.verify(unknown) shouldBe ChainVerification.Intact
    }

    @Test
    fun `events can only be appended inside the transaction that makes the change`() {
        val transaction = quoted()

        shouldThrow<IllegalTransactionStateException> {
            audit.append(AuditEvents.onInsert(transaction))
        }
    }

    @Test
    fun `the service's operations are audited, and idempotent replays add nothing`() {
        val service = TransactionService(provider, repository, clock)
        val quote = service.quote(uniqueKey(), Fixtures.waRequest())

        service.commit(quote.id)
        service.commit(quote.id)
        service.refund(quote.id, IdempotencyKey("service-refund"), RefundRequest.Full)
        service.refund(quote.id, IdempotencyKey("service-refund"), RefundRequest.Full)

        audit.trail(quote.id).map { it.draft.type } shouldBe listOf(
            AuditEventType.QUOTED,
            AuditEventType.COMMITTED,
            AuditEventType.REFUNDED,
        )
        audit.verify(quote.id) shouldBe ChainVerification.Intact
    }

    @Test
    fun `audit rows cannot be updated, deleted or truncated`() {
        val transaction = quoted()
        repository.insert(transaction)

        val update = shouldThrow<DataAccessException> {
            jdbc.sql("UPDATE tax_audit_event SET tax = 0 WHERE transaction_id = :id").param("id", transaction.id.value)
                .update()
        }
        val delete = shouldThrow<DataAccessException> {
            jdbc.sql("DELETE FROM tax_audit_event WHERE transaction_id = :id").param("id", transaction.id.value)
                .update()
        }
        val truncate = shouldThrow<DataAccessException> { jdbc.sql("TRUNCATE tax_audit_event").update() }

        listOf(update, delete, truncate).forEach { it.mostSpecificCause.message shouldContain "append-only" }
        audit.trail(transaction.id).size shouldBe 1
    }

    @Test
    fun `an edit that bypasses the triggers is caught by the hash chain`() {
        val transaction = quoted()
        repository.insert(transaction)
        repository.update(transaction.commit(later))

        // What someone with the table owner's rights could do; the chain is what still stands in their way.
        jdbc.sql("ALTER TABLE tax_audit_event DISABLE TRIGGER tax_audit_event_append_only").update()
        try {
            jdbc.sql("UPDATE tax_audit_event SET tax = 0.01 WHERE transaction_id = :id AND event_no = 1")
                .param("id", transaction.id.value)
                .update()
        } finally {
            jdbc.sql("ALTER TABLE tax_audit_event ENABLE TRIGGER tax_audit_event_append_only").update()
        }

        val result = audit.verify(transaction.id).shouldBeInstanceOf<ChainVerification.Broken>()
        result.eventNo shouldBe 1
        result.reason shouldContain "contents do not match"
    }
}
