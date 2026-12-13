package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.SampleData.eur
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.audit.TestTransactions.committed
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ProviderId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.time.Instant
import java.time.LocalDate

class AlertPolicySpec : FunSpec({
    val policy = AlertPolicy()

    fun mismatch(
        kind: MismatchKind,
        ours: Money? = usd("10.00"),
        theirs: Money? = usd("10.00"),
        estimated: Boolean = false,
    ) = Mismatch(TransactionId.random(), kind, ours, theirs, estimated)

    fun report(vararg mismatches: Mismatch, committedCount: Int = 10) = ReconciliationReport(
        providerId = ProviderId("rule-table"),
        taxDate = LocalDate.of(2026, 1, 15),
        generatedAt = Instant.parse("2026-01-16T02:30:00Z"),
        committedCount = committedCount,
        providerCount = committedCount,
        matchedCount = committedCount - mismatches.size,
        mismatches = mismatches.toList(),
        totals = emptyList(),
    )

    test("a clean report raises nothing") {
        policy.evaluate(report()) shouldBe null
    }

    test("kinds that mean tax is wrong in kind are always critical") {
        listOf(
            MismatchKind.MISSING_AT_PROVIDER,
            MismatchKind.NOT_COMMITTED_LOCALLY,
            MismatchKind.DUPLICATE_AT_PROVIDER,
            MismatchKind.CURRENCY_DIFFERS,
        ).forEach { policy.severity(mismatch(it, estimated = true)) shouldBe AlertSeverity.CRITICAL }
    }

    test("a small amount difference is a warning and a large one is critical") {
        policy.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = usd("10.01"))) shouldBe AlertSeverity.WARNING
        policy.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = usd("11.00"))) shouldBe AlertSeverity.WARNING
        policy.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = usd("11.01"))) shouldBe AlertSeverity.CRITICAL
        policy.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = usd("8.99"))) shouldBe AlertSeverity.CRITICAL
    }

    test("the threshold is in the transaction currency's minor units") {
        val yen = AlertPolicy(criticalMinorUnits = 100)

        yen.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, Money.of("1000", "JPY"), Money.of("1100", "JPY"))) shouldBe
            AlertSeverity.WARNING
        yen.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, Money.of("1000", "JPY"), Money.of("1101", "JPY"))) shouldBe
            AlertSeverity.CRITICAL
    }

    test("a difference on an estimate is only a warning, however large") {
        policy.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = usd("99.00"), estimated = true)) shouldBe
            AlertSeverity.WARNING
    }

    test("an amount difference without a computable difference is critical") {
        policy.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, ours = null)) shouldBe AlertSeverity.CRITICAL
        policy.severity(mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = eur("10.00"))) shouldBe AlertSeverity.CRITICAL
    }

    test("the alert takes the worst severity and summarizes counts by kind without customer data") {
        val missing = mismatch(MismatchKind.MISSING_AT_PROVIDER, theirs = null)
        val small = mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = usd("10.01"))

        val alert = policy.evaluate(report(missing, small, small.copy(transactionId = TransactionId.random())))!!

        alert.severity shouldBe AlertSeverity.CRITICAL
        alert.providerId shouldBe ProviderId("rule-table")
        alert.taxDate shouldBe LocalDate.of(2026, 1, 15)
        alert.mismatches.size shouldBe 3
        alert.summary shouldContain "3 mismatches for rule-table on 2026-01-15"
        alert.summary shouldContain "10 committed transactions"
        alert.summary shouldContain "2 AMOUNT_DIFFERS"
        alert.summary shouldContain "1 MISSING_AT_PROVIDER"
        alert.summary shouldNotContain missing.transactionId.toString()
    }

    test("a report of only small differences is a warning") {
        val alert = policy.evaluate(report(mismatch(MismatchKind.AMOUNT_DIFFERS, theirs = usd("10.01"))))!!

        alert.severity shouldBe AlertSeverity.WARNING
    }

    test("an alert for a committed transaction's own report lines up with the report") {
        val tx = committed()

        val alert = policy.evaluate(
            report(Mismatch(tx.id, MismatchKind.MISSING_AT_PROVIDER, tx.netTax, null)),
        )!!

        alert.mismatches.single().transactionId shouldBe tx.id
    }

    test("a negative threshold is rejected") {
        shouldThrow<IllegalArgumentException> { AlertPolicy(-1) }
    }
})
