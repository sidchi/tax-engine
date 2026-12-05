package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.sum
import io.github.sidchi.tax.provider.ProviderId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.Currency

class RefundPropertySpec : FunSpec({
    val now = Instant.parse("2026-01-15T10:00:00Z")
    val usd = Currency.getInstance("USD")
    val lineId = LineId("plan")
    val roundingModes = listOf(RoundingMode.HALF_UP, RoundingMode.HALF_EVEN, RoundingMode.DOWN, RoundingMode.UP)

    test("any split of a line into refunds credits exactly its tax per jurisdiction, and never more on the way") {
        checkAll(
            // Refund parts in cents; the line is priced at their sum, so the last part empties it.
            Arb.list(Arb.long(100L..2_000_000L), 1..6),
            Arb.element(roundingModes),
            Arb.enum<PricingMode>(),
        ) { parts, mode, pricing ->
            val price = Money(BigDecimal.valueOf(parts.sum(), 2), usd)
            val request = TaxRequest(
                currency = usd,
                transactionDate = SampleData.defaultDate,
                lines = listOf(SampleData.line(lineId.value, price.amount.toPlainString())),
                shipTo = SampleData.usAddress,
                billTo = null,
                pricingMode = pricing,
                rounding = RoundingPolicy(RoundingPolicy.DEFAULT.level, mode),
            )
            val levies = listOf(
                SampleData.levy(JurisdictionLevel.STATE, "S", "6.5"),
                SampleData.levy(JurisdictionLevel.COUNTY, "C", "1.375"),
                SampleData.levy(JurisdictionLevel.CITY, "Y", "2.25"),
            )
            val quote = QuoteCalculator.calculate(request, mapOf(lineId to levies))
            var tx = TaxTransaction.quoted(
                IdempotencyKey("q"),
                Fingerprint.of(request),
                ProviderId("rule-table"),
                request.transactionDate,
                quote,
                now,
            ).commit(now)
            checkNotNull(tx.refundableAmount(lineId)) shouldBe price

            parts.forEachIndexed { index, cents ->
                val amount = Money(BigDecimal.valueOf(cents, 2), usd)
                tx = tx.refund(IdempotencyKey("r$index"), RefundRequest.Lines(listOf(LineRefund(lineId, amount))), now)

                quote.lines.single().jurisdictions.forEach { charged ->
                    val credited = tx.refunds
                        .flatMap { it.credit.lines.single().jurisdictions }
                        .filter { it.levy == charged.levy }
                        .map { it.tax }
                        .sum(usd)
                    (credited <= charged.tax) shouldBe true
                }
            }

            tx.status shouldBe TransactionStatus.REFUNDED
            tx.refundedTax shouldBe quote.totalTax
            tx.refunds.map { it.credit.subtotal }.sum(usd) shouldBe quote.subtotal
        }
    }
})
