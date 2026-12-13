package io.github.sidchi.tax.audit

import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.audit.TestTransactions.committed
import io.github.sidchi.tax.audit.TestTransactions.committedAt
import io.github.sidchi.tax.audit.TestTransactions.created
import io.github.sidchi.tax.audit.TestTransactions.partialRefund
import io.github.sidchi.tax.audit.TestTransactions.quoted
import io.github.sidchi.tax.audit.TestTransactions.refundedAt
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class AuditEventsSpec : FunSpec({
    context("inserting") {
        test("a new quote is one QUOTED event carrying the quoted tax") {
            val transaction = quoted()

            val events = AuditEvents.onInsert(transaction)

            events shouldHaveSize 1
            events.single().run {
                type shouldBe AuditEventType.QUOTED
                statusFrom.shouldBeNull()
                statusTo shouldBe TransactionStatus.QUOTED
                tax shouldBe usd("10.10")
                transactionId shouldBe transaction.id
                providerId shouldBe transaction.providerId
                occurredAt shouldBe created
                estimated shouldBe false
            }
        }

        test("an estimated quote is flagged in its event") {
            AuditEvents.onInsert(quoted(estimated = true)).single().estimated shouldBe true
        }

        test("a transaction stored already refunded gets the events that explain it") {
            val refunded = partialRefund(committed()).refund(IdempotencyKey("refund-2"), RefundRequest.Full, refundedAt)

            val events = AuditEvents.onInsert(refunded)

            events.map { it.type } shouldBe listOf(
                AuditEventType.QUOTED,
                AuditEventType.COMMITTED,
                AuditEventType.REFUNDED,
                AuditEventType.REFUNDED,
            )
            events.map { it.statusTo } shouldBe listOf(
                TransactionStatus.QUOTED,
                TransactionStatus.COMMITTED,
                TransactionStatus.PARTIALLY_REFUNDED,
                TransactionStatus.REFUNDED,
            )
        }

        test("a transaction stored already voided is quoted, then voided") {
            val events = AuditEvents.onInsert(quoted().void(committedAt))

            events.map { it.type } shouldBe listOf(AuditEventType.QUOTED, AuditEventType.VOIDED)
        }
    }

    context("updating") {
        test("a commit is a COMMITTED event from QUOTED at the commit time") {
            val transaction = quoted().commit(committedAt)

            val event = AuditEvents.onUpdate(TransactionStatus.QUOTED, transaction, emptyList()).single()

            event.type shouldBe AuditEventType.COMMITTED
            event.statusFrom shouldBe TransactionStatus.QUOTED
            event.statusTo shouldBe TransactionStatus.COMMITTED
            event.occurredAt shouldBe committedAt
            event.tax shouldBe usd("10.10")
        }

        test("a void records the status it left") {
            val fromQuoted = AuditEvents.onUpdate(TransactionStatus.QUOTED, quoted().void(committedAt), emptyList())
            val fromCommitted =
                AuditEvents.onUpdate(TransactionStatus.COMMITTED, committed().void(refundedAt), emptyList())

            fromQuoted.single().statusFrom shouldBe TransactionStatus.QUOTED
            fromCommitted.single().statusFrom shouldBe TransactionStatus.COMMITTED
            fromCommitted.single().type shouldBe AuditEventType.VOIDED
        }

        test("a refund records its sequence, key and credited amount") {
            val refunded = partialRefund(committed(), "refund-7")

            val event = AuditEvents.onUpdate(TransactionStatus.COMMITTED, refunded, refunded.refunds).single()

            event.type shouldBe AuditEventType.REFUNDED
            event.refundSequence shouldBe 1
            event.idempotencyKey shouldBe IdempotencyKey("refund-7")
            event.tax shouldBe usd("5.05")
            event.statusFrom shouldBe TransactionStatus.COMMITTED
            event.statusTo shouldBe TransactionStatus.PARTIALLY_REFUNDED
            event.occurredAt shouldBe refundedAt
        }

        test("several refunds saved together walk the state machine one step each") {
            val refunded = partialRefund(committed()).refund(IdempotencyKey("refund-2"), RefundRequest.Full, refundedAt)

            val events = AuditEvents.onUpdate(TransactionStatus.COMMITTED, refunded, refunded.refunds)

            events.map { it.statusFrom to it.statusTo } shouldBe listOf(
                TransactionStatus.COMMITTED to TransactionStatus.PARTIALLY_REFUNDED,
                TransactionStatus.PARTIALLY_REFUNDED to TransactionStatus.REFUNDED,
            )
            events.map { it.refundSequence } shouldBe listOf(1, 2)
        }

        test("saving without a change records nothing") {
            val transaction = committed()

            AuditEvents.onUpdate(TransactionStatus.COMMITTED, transaction, emptyList()).shouldBeEmpty()
        }

        test("a status change that no operation can produce is rejected rather than logged wrongly") {
            shouldThrow<IllegalArgumentException> {
                AuditEvents.onUpdate(TransactionStatus.COMMITTED, quoted(), emptyList())
            }
        }
    }
})
