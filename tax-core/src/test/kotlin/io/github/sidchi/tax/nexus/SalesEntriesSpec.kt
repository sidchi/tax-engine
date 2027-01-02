package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.audit.TestTransactions
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.nexus.NexusFixtures.usd
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class SalesEntriesSpec : FunSpec({
    val destination = SaleDestination.of(SampleData.usAddress)

    fun TaxTransaction.located() = copy(nexus = NexusAssessment(destination))

    val quoted = TestTransactions.quoted().located()
    val committed = quoted.commit(TestTransactions.committedAt)

    test("a destination counts towards its country and its state, and holds no street") {
        destination.jurisdictions.map { it.code } shouldBe listOf("US", "US-WA")
        SaleDestination(destination.country).jurisdictions.map { it.code } shouldBe listOf("US")
    }

    test("a quote is not a sale") {
        SalesEntries.onInsert(quoted).shouldBeEmpty()
    }

    test("a commit records the net sale once per destination jurisdiction, dated at the tax point") {
        val entries = SalesEntries.onUpdate(TransactionStatus.QUOTED, committed, emptyList())

        entries.map { it.key } shouldBe listOf("${quoted.id.value}:sale:US", "${quoted.id.value}:sale:US-WA")
        entries.map { it.amount }.toSet() shouldBe setOf(usd("100.00"))
        entries.map { it.transactions }.toSet() shouldBe setOf(1)
        entries.map { it.date }.toSet() shouldBe setOf(LocalDate.of(2026, 1, 15))
    }

    test("a refund takes back sales but not the transaction") {
        val refunded = TestTransactions.partialRefund(committed)

        val entries = SalesEntries.onUpdate(TransactionStatus.COMMITTED, refunded, refunded.refunds)

        entries.map { it.amount }.toSet() shouldBe setOf(usd("-50.00"))
        entries.map { it.transactions }.toSet() shouldBe setOf(0)
    }

    test("voiding a commit takes back both; voiding a quote records nothing") {
        val voided = committed.void(TestTransactions.refundedAt)

        val reversal = SalesEntries.onUpdate(TransactionStatus.COMMITTED, voided, emptyList())
        reversal.map { it.amount }.toSet() shouldBe setOf(usd("-100.00"))
        reversal.map { it.transactions }.toSet() shouldBe setOf(-1)
        val abandoned = quoted.void(TestTransactions.refundedAt)
        SalesEntries.onUpdate(TransactionStatus.QUOTED, abandoned, emptyList()).shouldBeEmpty()
    }

    test("a transaction inserted with refunds already issued records the sale and the credits") {
        val refunded = TestTransactions.partialRefund(committed)

        SalesEntries.onInsert(refunded).map { it.amount }.toSet() shouldBe setOf(usd("100.00"), usd("-50.00"))
    }

    test("a transaction without a known destination records nothing") {
        SalesEntries.onInsert(TestTransactions.committed()).shouldBeEmpty()
    }
})
