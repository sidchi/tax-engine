package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.SampleData.eur
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.audit.TestTransactions
import io.github.sidchi.tax.audit.TestTransactions.committed
import io.github.sidchi.tax.audit.TestTransactions.partialRefund
import io.github.sidchi.tax.audit.TestTransactions.quoted
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.provider.ProviderId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.time.LocalDate

class ReconciliationSpec : FunSpec({
    val provider = ProviderId("rule-table")
    val date = LocalDate.of(2026, 1, 15)
    val now = Instant.parse("2026-01-16T02:30:00Z")

    fun record(transaction: TaxTransaction, tax: Money = transaction.netTax, id: String = "rule-table") =
        ProviderRecord(transaction.id, ProviderId(id), tax)

    fun run(
        transactions: List<TaxTransaction>,
        records: List<ProviderRecord>,
        tolerance: Tolerance = Tolerance(),
    ) = Reconciliation.compare(provider, date, transactions, records, tolerance, now)

    test("books that agree reconcile cleanly") {
        val a = committed()
        val b = committed()

        val report = run(listOf(a, b), listOf(record(a), record(b)))

        report.isClean shouldBe true
        report.committedCount shouldBe 2
        report.providerCount shouldBe 2
        report.matchedCount shouldBe 2
        report.totals.single().run {
            currency.currencyCode shouldBe "USD"
            committed shouldBe usd("20.20")
            this.provider shouldBe usd("20.20")
            difference shouldBe usd("0")
        }
        report.providerId shouldBe provider
        report.taxDate shouldBe date
        report.generatedAt shouldBe now
    }

    test("refunds are compared as net tax") {
        val refunded = partialRefund(committed())

        run(listOf(refunded), listOf(record(refunded))).isClean shouldBe true
        run(listOf(refunded), listOf(record(refunded, usd("10.10")))).mismatches.single().kind shouldBe
            MismatchKind.AMOUNT_DIFFERS
        refunded.netTax shouldBe usd("5.05")
    }

    test("a different amount is reported with both sides and the difference") {
        val tx = committed()

        val report = run(listOf(tx), listOf(record(tx, usd("10.00"))))

        report.matchedCount shouldBe 0
        report.mismatches.single().run {
            transactionId shouldBe tx.id
            kind shouldBe MismatchKind.AMOUNT_DIFFERS
            committedTax shouldBe usd("10.10")
            providerTax shouldBe usd("10.00")
            difference shouldBe usd("-0.10")
            estimated shouldBe false
        }
        report.totals.single().difference shouldBe usd("-0.10")
    }

    test("a tolerance forgives small differences and nothing larger") {
        val tx = committed()
        val tolerance = Tolerance(minorUnits = 1)

        run(listOf(tx), listOf(record(tx, usd("10.09"))), tolerance).isClean shouldBe true
        run(listOf(tx), listOf(record(tx, usd("10.11"))), tolerance).isClean shouldBe true
        run(listOf(tx), listOf(record(tx, usd("10.08"))), tolerance).mismatches.single().kind shouldBe
            MismatchKind.AMOUNT_DIFFERS
    }

    test("the default tolerance is exact") {
        val tx = committed()

        run(listOf(tx), listOf(record(tx, usd("10.11")))).isClean shouldBe false
    }

    test("tolerance is in the currency's own minor units") {
        Tolerance(1).allows(Money.of("1", "JPY")) shouldBe true
        Tolerance(1).allows(Money.of("2", "JPY")) shouldBe false
        Tolerance(1).allows(Money.of("0.001", "KWD")) shouldBe true
        Tolerance(1).allows(Money.of("0.002", "KWD")) shouldBe false
        shouldThrow<IllegalArgumentException> { Tolerance(-1) }
    }

    test("a committed transaction the provider does not have is missing") {
        val tx = committed()

        val report = run(listOf(tx), emptyList())

        report.mismatches.single().run {
            kind shouldBe MismatchKind.MISSING_AT_PROVIDER
            committedTax shouldBe usd("10.10")
            providerTax shouldBe null
            difference shouldBe null
        }
        report.matchedCount shouldBe 0
    }

    test("a provider record the engine does not know is reported") {
        val stranger = ProviderRecord(TestTransactions.quoted().id, provider, usd("3.00"))

        val report = run(emptyList(), listOf(stranger))

        report.mismatches.single().run {
            transactionId shouldBe stranger.transactionId
            kind shouldBe MismatchKind.NOT_COMMITTED_LOCALLY
            committedTax shouldBe null
            providerTax shouldBe usd("3.00")
        }
        report.committedCount shouldBe 0
    }

    test("voided and merely quoted transactions are not committed, so a provider record for them is a mismatch") {
        val voided = committed().void(Instant.parse("2026-01-15T12:00:00Z"))
        val quoted = quoted()

        val report = run(listOf(voided, quoted), listOf(record(voided, usd("10.10")), record(quoted, usd("10.10"))))

        report.committedCount shouldBe 0
        report.mismatches.map { it.kind }.toSet() shouldBe setOf(MismatchKind.NOT_COMMITTED_LOCALLY)
        report.mismatches.map { it.transactionId }.toSet() shouldBe setOf(voided.id, quoted.id)
    }

    test("a transaction recorded twice by the provider is a duplicate") {
        val tx = committed()

        val report = run(listOf(tx), listOf(record(tx), record(tx)))

        report.mismatches.single().kind shouldBe MismatchKind.DUPLICATE_AT_PROVIDER
        report.totals.single().provider shouldBe usd("20.20")
    }

    test("duplicates of a transaction the engine does not count are still duplicates") {
        val stranger = quoted()

        val report = run(emptyList(), listOf(record(stranger, usd("1")), record(stranger, usd("1"))))

        report.mismatches.single().kind shouldBe MismatchKind.DUPLICATE_AT_PROVIDER
    }

    test("a record in another currency is a currency mismatch, not an amount difference") {
        val tx = committed()

        val report = run(listOf(tx), listOf(record(tx, eur("10.10"))))

        report.mismatches.single().run {
            kind shouldBe MismatchKind.CURRENCY_DIFFERS
            difference shouldBe null
        }
        report.totals.map { it.currency.currencyCode } shouldBe listOf("EUR", "USD")
    }

    test("another provider's transactions are not part of this reconciliation") {
        val ours = committed()
        val theirs = committed(provider = "vertex")

        val report = run(listOf(ours, theirs), listOf(record(ours)))

        report.isClean shouldBe true
        report.committedCount shouldBe 1
    }

    test("an estimate is flagged so a difference on it can be told apart") {
        val estimate = committed(estimated = true)

        val report = run(listOf(estimate), listOf(record(estimate, usd("9.00"))))

        report.mismatches.single().estimated shouldBe true
    }

    test("mismatches come out in a stable order: ours by creation, then the provider's strangers by id") {
        val first = committed()
        val second = committed()
        val strangers = List(3) { ProviderRecord(TestTransactions.quoted().id, provider, usd("1")) }

        val report = run(listOf(second, first), strangers)

        val ids = report.mismatches.map { it.transactionId }
        ids.take(2).toSet() shouldBe setOf(first.id, second.id)
        ids.drop(2) shouldBe strangers.map { it.transactionId }.sortedBy { it.toString() }
        report.countsByKind() shouldBe mapOf(
            MismatchKind.MISSING_AT_PROVIDER to 2,
            MismatchKind.NOT_COMMITTED_LOCALLY to 3,
        )
    }

    test("no transactions and no records is a clean, empty report") {
        val report = run(emptyList(), emptyList())

        report.isClean shouldBe true
        report.mismatches.shouldBeEmpty()
        report.totals.shouldBeEmpty()
        report.countsByKind() shouldBe emptyMap<MismatchKind, Int>()
    }
})
