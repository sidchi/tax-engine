package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.domain.Discount
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.PricingMode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import java.math.BigDecimal

class FingerprintSpec : FunSpec({
    val base = SampleData.request(listOf(line("a", "19.90", quantity = "2"), line("b", "5.00")))

    test("is a 64-character lower-case SHA-256 hex digest and is deterministic") {
        Fingerprint.of(base).hex shouldMatch Regex("[0-9a-f]{64}")
        Fingerprint.of(base) shouldBe Fingerprint.of(base.copy())
    }

    test("ignores how a number is written: 19.9 and 19.90 are the same price") {
        val respelled = SampleData.request(listOf(line("a", "19.9", quantity = "2.0"), line("b", "5")))

        Fingerprint.of(respelled) shouldBe Fingerprint.of(base)
    }

    test("changes with anything that can change the tax") {
        val variants = listOf(
            SampleData.request(listOf(line("a", "19.91", quantity = "2"), line("b", "5.00"))),
            SampleData.request(listOf(line("a", "19.90", quantity = "3"), line("b", "5.00"))),
            SampleData.request(listOf(line("a", "19.90", quantity = "2", taxCode = "GENERAL"), line("b", "5.00"))),
            SampleData.request(listOf(line("b", "5.00"), line("a", "19.90", quantity = "2"))),
            SampleData.request(
                listOf(
                    line("a", "19.90", quantity = "2", discounts = listOf(Discount.Percentage(BigDecimal("0.1")))),
                    line("b", "5.00"),
                ),
            ),
            base.copy(pricingMode = PricingMode.TAX_INCLUSIVE),
            base.copy(transactionDate = base.transactionDate.plusDays(1)),
            base.copy(shipTo = SampleData.waOutsideCityAddress),
            base.copy(shipTo = null, billTo = base.shipTo),
        )

        variants.map { Fingerprint.of(it) }.toSet().size shouldBe variants.size
        variants.forEach { Fingerprint.of(it) shouldNotBe Fingerprint.of(base) }
    }

    test("fixed and percentage discounts of the same number are different requests") {
        val fixed = SampleData.request(listOf(line("a", "10.00", discounts = listOf(Discount.Fixed(usd("0.1"))))))
        val percent = SampleData.request(
            listOf(line("a", "10.00", discounts = listOf(Discount.Percentage(BigDecimal("0.1"))))),
        )

        Fingerprint.of(fixed) shouldNotBe Fingerprint.of(percent)
    }

    test("refund fingerprints distinguish full refunds, lines and amounts, but not number spelling") {
        val a = LineId("a")
        val half = RefundRequest.Lines(listOf(LineRefund(a, usd("5.00"))))

        Fingerprint.of(half) shouldBe Fingerprint.of(RefundRequest.Lines(listOf(LineRefund(a, usd("5")))))
        Fingerprint.of(half) shouldNotBe Fingerprint.of(RefundRequest.Lines(listOf(LineRefund(a, usd("5.01")))))
        Fingerprint.of(half) shouldNotBe Fingerprint.of(RefundRequest.Lines(listOf(LineRefund(LineId("b"), usd("5")))))
        Fingerprint.of(half) shouldNotBe Fingerprint.of(RefundRequest.Full)
    }

    test("rejects anything that is not a hex SHA-256 digest") {
        shouldThrow<IllegalArgumentException> { Fingerprint("abc") }
        shouldThrow<IllegalArgumentException> { Fingerprint("A".repeat(64)) }
    }
})
