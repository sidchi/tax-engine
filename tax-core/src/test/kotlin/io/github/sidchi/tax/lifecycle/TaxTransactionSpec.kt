package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.eur
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.JurisdictionRate
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.time.Instant

class TaxTransactionSpec : FunSpec({
    val created = Instant.parse("2026-01-15T10:00:00Z")
    val later = Instant.parse("2026-01-15T11:00:00Z")
    val state = SampleData.levy(JurisdictionLevel.STATE, "WA", "6.5")
    val city = SampleData.levy(JurisdictionLevel.CITY, "WA-SAMPLE", "3.6")
    val seat = LineId("seat")
    val addon = LineId("addon")

    fun transaction(request: TaxRequest, levies: List<JurisdictionRate> = listOf(state, city)): TaxTransaction {
        val quote = QuoteCalculator.calculate(request, request.lines.associate { it.id to levies })
        return TaxTransaction.quoted(
            idempotencyKey = IdempotencyKey("checkout-1"),
            fingerprint = Fingerprint.of(request),
            providerId = ProviderId("rule-table"),
            transactionDate = request.transactionDate,
            quote = quote,
            now = created,
        )
    }

    // seat: 100.00 → 6.50 state + 3.60 city; addon: 19.99 → 1.30 state + 0.72 city. Total tax 12.12.
    val usRequest = SampleData.request(listOf(line("seat", "100.00"), line("addon", "19.99")))
    val quoted = transaction(usRequest)
    val committed = quoted.commit(later)

    fun key(value: String) = IdempotencyKey(value)

    fun lines(vararg refunds: Pair<LineId, String>) =
        RefundRequest.Lines(refunds.map { (id, amount) -> LineRefund(id, usd(amount)) })

    context("quote and commit") {
        test("a new transaction is quoted and owes nothing until it is committed") {
            quoted.status shouldBe TransactionStatus.QUOTED
            quoted.version shouldBe 0
            quoted.quote.totalTax shouldBe usd("12.12")
            quoted.netTax shouldBe usd("0")
        }

        test("commit makes exactly the quoted tax owed, without recalculating it") {
            committed.status shouldBe TransactionStatus.COMMITTED
            committed.quote shouldBeSameInstanceAs quoted.quote
            committed.netTax shouldBe usd("12.12")
            committed.updatedAt shouldBe later
            committed.createdAt shouldBe created
        }

        test("replaying a commit, even after a refund, returns the transaction unchanged") {
            committed.commit(later.plusSeconds(1)) shouldBeSameInstanceAs committed
            val refunded = committed.refund(key("r1"), lines(seat to "10.00"), later)
            refunded.commit(later.plusSeconds(1)) shouldBeSameInstanceAs refunded
        }

        test("a voided transaction cannot be committed") {
            val error = shouldThrow<LifecycleException.IllegalTransition> { quoted.void(later).commit(later) }
            error.status shouldBe TransactionStatus.VOIDED
            error.action shouldBe "commit"
        }
    }

    context("void") {
        test("voids an abandoned quote or a committed sale whose payment failed; nothing is owed afterwards") {
            listOf(quoted, committed).forEach {
                val voided = it.void(later)
                voided.status shouldBe TransactionStatus.VOIDED
                voided.netTax shouldBe usd("0")
            }
        }

        test("replaying a void returns the transaction unchanged") {
            val voided = committed.void(later)
            voided.void(later.plusSeconds(1)) shouldBeSameInstanceAs voided
        }

        test("is refused once a refund exists, because the credit has already been reported") {
            val partial = committed.refund(key("r1"), lines(seat to "10.00"), later)
            shouldThrow<LifecycleException.IllegalTransition> { partial.void(later) }
            shouldThrow<LifecycleException.IllegalTransition> {
                committed.refund(key("r1"), RefundRequest.Full, later).void(later)
            }
        }
    }

    context("refund") {
        test("a full refund credits exactly the committed tax, jurisdiction by jurisdiction") {
            val refunded = committed.refund(key("r1"), RefundRequest.Full, later)

            refunded.status shouldBe TransactionStatus.REFUNDED
            refunded.refundedTax shouldBe usd("12.12")
            refunded.netTax shouldBe usd("0")
            val credit = refunded.refunds.single().credit
            credit.jurisdictions shouldContainExactly committed.quote.jurisdictions
            credit.subtotal shouldBe usd("119.99")
            credit.estimated shouldBe false
        }

        test("a credit against an estimated quote is itself marked estimated") {
            val estimated = committed.copy(quote = committed.quote.copy(estimated = true))

            val credit = estimated.refund(key("r1"), lines(seat to "50.00"), later).refunds.single().credit

            credit.estimated shouldBe true
            credit.totalTax shouldBe usd("5.05")
        }

        test("a partial refund of one line credits that line's tax pro rata at the original rates") {
            val partial = committed.refund(key("r1"), lines(seat to "50.00"), later)

            partial.status shouldBe TransactionStatus.PARTIALLY_REFUNDED
            val creditLine = partial.refunds.single().credit.lines.single()
            creditLine.lineId shouldBe seat
            creditLine.taxableAmount shouldBe usd("50.00")
            creditLine.jurisdictions.map { it.tax } shouldContainExactly listOf(usd("3.25"), usd("1.80"))
            partial.refundableAmount(seat) shouldBe usd("50.00")
            partial.refundableAmount(addon) shouldBe usd("19.99")
            partial.netTax shouldBe usd("7.07")
        }

        test("refunding the rest of every line moves the transaction to refunded") {
            val done = committed
                .refund(key("r1"), lines(seat to "50.00"), later)
                .refund(key("r2"), lines(seat to "50.00", addon to "19.99"), later)

            done.status shouldBe TransactionStatus.REFUNDED
            done.refundedTax shouldBe usd("12.12")
            done.refunds.map { it.sequence } shouldContainExactly listOf(1, 2)
        }

        test("a full refund after a partial one credits only what is left") {
            val done = committed
                .refund(key("r1"), lines(seat to "50.00"), later)
                .refund(key("r2"), RefundRequest.Full, later)

            done.refunds[1].credit.totalTax shouldBe usd("7.07")
            done.refundedTax shouldBe usd("12.12")
        }

        test("cumulative rounding: the refund that empties a line credits exactly the remainder") {
            // 1.00 at 10% owes 0.10. Rounding each third on its own would credit 0.03 three times and strand a cent.
            val tenPercent = SampleData.levy(JurisdictionLevel.STATE, "S", "10")
            val tx = transaction(SampleData.request(listOf(line("a", "1.00"))), listOf(tenPercent)).commit(later)
            val a = LineId("a")

            val done = tx
                .refund(key("r1"), lines(a to "0.33"), later)
                .refund(key("r2"), lines(a to "0.33"), later)
                .refund(key("r3"), lines(a to "0.34"), later)

            done.refunds.map { it.credit.totalTax } shouldContainExactly listOf(usd("0.03"), usd("0.04"), usd("0.03"))
            done.refundedTax shouldBe usd("0.10")
            done.status shouldBe TransactionStatus.REFUNDED
        }

        test("tax-inclusive refunds are measured against the tax-inclusive price and extract the tax") {
            val vat = SampleData.levy(JurisdictionLevel.COUNTRY, "DE", "19", SampleData.DE)
            val request = SampleData.request(
                listOf(line("plan", "119.00", currency = "EUR")),
                currency = "EUR",
                pricingMode = PricingMode.TAX_INCLUSIVE,
                shipTo = SampleData.deAddress,
            )
            val tx = transaction(request, listOf(vat)).commit(later)
            val plan = LineId("plan")

            val half = tx.refund(key("r1"), RefundRequest.Lines(listOf(LineRefund(plan, eur("59.50")))), later)
            val credit = half.refunds.single().credit.lines.single()
            credit.tax shouldBe eur("9.50")
            credit.taxableAmount shouldBe eur("50.00")
            credit.total shouldBe eur("59.50")
            half.refundableAmount(plan) shouldBe eur("59.50")

            val done = half.refund(key("r2"), RefundRequest.Full, later)
            done.refundedTax shouldBe eur("19.00")
            done.status shouldBe TransactionStatus.REFUNDED
        }

        test("replaying a refund with the same key and request returns the transaction unchanged") {
            val partial = committed.refund(key("r1"), lines(seat to "50.00"), later)

            partial.refund(key("r1"), lines(seat to "50.0"), later.plusSeconds(5)) shouldBeSameInstanceAs partial
            partial.refunds shouldHaveSize 1
            partial.refund(key("r1")) shouldBe partial.refunds.single()
        }

        test("reusing a refund key for a different refund is a conflict") {
            val partial = committed.refund(key("r1"), lines(seat to "50.00"), later)

            shouldThrow<LifecycleException.IdempotencyConflict> {
                partial.refund(key("r1"), lines(seat to "40.00"), later)
            }.key shouldBe key("r1")
        }

        test("two refunds of the same amount with different keys are both issued") {
            val twice = committed
                .refund(key("r1"), lines(seat to "10.00"), later)
                .refund(key("r2"), lines(seat to "10.00"), later)

            twice.refunds shouldHaveSize 2
            twice.refundableAmount(seat) shouldBe usd("80.00")
        }

        test("is refused before commit, after a void and once everything is refunded") {
            shouldThrow<LifecycleException.IllegalTransition> { quoted.refund(key("r1"), RefundRequest.Full, later) }
                .status shouldBe TransactionStatus.QUOTED
            shouldThrow<LifecycleException.IllegalTransition> {
                committed.void(later).refund(key("r1"), RefundRequest.Full, later)
            }
            shouldThrow<LifecycleException.IllegalTransition> {
                committed.refund(key("r1"), RefundRequest.Full, later).refund(key("r2"), RefundRequest.Full, later)
            }
        }

        test("rejects more than is still refundable, an unknown line and a foreign currency") {
            val partial = committed.refund(key("r1"), lines(seat to "90.00"), later)

            shouldThrow<LifecycleException.InvalidRefund> { partial.refund(key("r2"), lines(seat to "10.01"), later) }
                .message shouldContain "exceeds the 10.00 USD still refundable"
            shouldThrow<LifecycleException.InvalidRefund> {
                partial.refund(key("r2"), lines(LineId("nope") to "1.00"), later)
            }.lineId shouldBe LineId("nope")
            shouldThrow<LifecycleException.InvalidRefund> {
                partial.refund(key("r2"), RefundRequest.Lines(listOf(LineRefund(seat, eur("1.00")))), later)
            }
        }
    }

    context("refund requests") {
        test("need positive amounts in whole minor units and each line at most once") {
            shouldThrow<IllegalArgumentException> { LineRefund(seat, usd("0")) }
            shouldThrow<IllegalArgumentException> { LineRefund(seat, usd("1.005")) }
            shouldThrow<IllegalArgumentException> { RefundRequest.Lines(emptyList()) }
            shouldThrow<IllegalArgumentException> { lines(seat to "1.00", seat to "2.00") }
        }
    }

    context("aggregate invariants") {
        test("refunds must be numbered 1..n and only exist on refunded transactions") {
            val partial = committed.refund(key("r1"), lines(seat to "10.00"), later)
            val refund = partial.refunds.single()

            shouldThrow<IllegalArgumentException> { partial.copy(refunds = listOf(refund.copy(sequence = 2))) }
            shouldThrow<IllegalArgumentException> { partial.copy(status = TransactionStatus.COMMITTED) }
            shouldThrow<IllegalArgumentException> { partial.copy(refunds = listOf(refund, refund.copy(sequence = 2))) }
            shouldThrow<IllegalArgumentException> { partial.copy(version = -1) }
        }
    }
})
