package io.github.sidchi.tax.audit

import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.audit.TestTransactions.chain
import io.github.sidchi.tax.audit.TestTransactions.committed
import io.github.sidchi.tax.audit.TestTransactions.partialRefund
import io.github.sidchi.tax.audit.TestTransactions.quoted
import io.github.sidchi.tax.lifecycle.TransactionId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant

class AuditChainSpec : FunSpec({
    val id = TransactionId.random()
    val transaction = partialRefund(committed()).let { it.copy(id = id) }
    val trail = chain(AuditEvents.onInsert(transaction))

    fun broken(events: List<AuditEvent>) = AuditChain.verify(events).shouldBeInstanceOf<ChainVerification.Broken>()

    test("a trail built by the chain verifies") {
        trail.map { it.eventNo } shouldBe listOf(1, 2, 3)
        trail.first().previousHash shouldBe AuditChain.GENESIS
        AuditChain.verify(trail) shouldBe ChainVerification.Intact
    }

    test("each event commits to its predecessor") {
        trail.zipWithNext().forEach { (before, after) -> after.previousHash shouldBe before.hash }
        trail.map { it.hash }.toSet().size shouldBe trail.size
    }

    test("an empty trail is intact") {
        AuditChain.verify(emptyList()) shouldBe ChainVerification.Intact
    }

    test("sealing is deterministic") {
        val draft = trail[1].draft

        AuditChain.seal(draft, 2, trail[0].hash) shouldBe trail[1]
    }

    test("an edited amount is detected at the edited event") {
        val tampered = trail.toMutableList()
        tampered[1] = tampered[1].copy(draft = tampered[1].draft.copy(tax = usd("0.01")))

        val result = broken(tampered)

        result.eventNo shouldBe 2
        result.reason shouldContain "contents do not match"
    }

    test("an edit that recomputes its own hash is still caught by the next event") {
        val forged = AuditChain.seal(trail[1].draft.copy(tax = usd("0.01")), 2, trail[0].hash)
        val tampered = listOf(trail[0], forged, trail[2])

        val result = broken(tampered)

        result.eventNo shouldBe 3
        result.reason shouldContain "does not follow"
    }

    test("a deleted event is detected") {
        val result = broken(listOf(trail[0], trail[2]))

        result.eventNo shouldBe 3
        result.reason shouldContain "expected event 2"
    }

    test("a trail missing its first event is detected") {
        val result = broken(trail.drop(1))

        result.eventNo shouldBe 2
        result.reason shouldContain "expected event 1"
    }

    test("an event from another transaction is detected") {
        val foreign = chain(AuditEvents.onInsert(quoted())).first()
        val result = broken(listOf(trail[0], foreign.copy(eventNo = 2, previousHash = trail[0].hash)))

        result.eventNo shouldBe 2
    }

    test("every field of an event changes its hash") {
        val base = trail[2].draft
        val variants = listOf(
            base.copy(transactionId = TransactionId.random()),
            base.copy(type = AuditEventType.VOIDED),
            base.copy(statusFrom = null),
            base.copy(statusTo = io.github.sidchi.tax.lifecycle.TransactionStatus.VOIDED),
            base.copy(tax = usd("5.06")),
            base.copy(estimated = true),
            base.copy(refundSequence = 2),
            base.copy(idempotencyKey = null),
            base.copy(occurredAt = base.occurredAt.plusSeconds(1)),
        )

        variants.forEach { AuditChain.seal(it, 3, trail[1].hash).hash shouldNotBe trail[2].hash }
    }

    test("time beyond microseconds does not change the hash, because the database cannot store it") {
        val draft = trail[0].draft.copy(occurredAt = Instant.parse("2026-01-15T10:00:00.123456789Z"))
        val stored = draft.copy(occurredAt = Instant.parse("2026-01-15T10:00:00.123456Z"))

        AuditChain.seal(draft, 1, AuditChain.GENESIS).hash shouldBe AuditChain.seal(stored, 1, AuditChain.GENESIS).hash
    }

    test("a hash must be 64 lower-case hex characters") {
        shouldThrow<IllegalArgumentException> { AuditHash("abc") }
        shouldThrow<IllegalArgumentException> { AuditHash("G".repeat(64)) }
    }

    test("event numbers start at 1") {
        shouldThrow<IllegalArgumentException> { AuditChain.seal(trail[0].draft, 0, AuditChain.GENESIS) }
    }
})
