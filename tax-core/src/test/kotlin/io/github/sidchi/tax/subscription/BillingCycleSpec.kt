package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.SampleData.usd
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

class BillingCycleSpec : FunSpec({
    fun date(text: String) = LocalDate.parse(text)

    fun period(start: String, end: String) = ServicePeriod(date(start), date(end))

    test("a cycle anchored on the 31st returns to the 31st after short months") {
        val cycle = BillingCycle(date("2026-01-31"), BillingInterval.MONTHLY)

        (0..3).map { cycle.period(it) } shouldContainExactly listOf(
            period("2026-01-31", "2026-02-28"),
            period("2026-02-28", "2026-03-31"),
            period("2026-03-31", "2026-04-30"),
            period("2026-04-30", "2026-05-31"),
        )
    }

    test("an annual cycle anchored on a leap day bills on 28 February in other years") {
        val cycle = BillingCycle(date("2028-02-29"), BillingInterval.ANNUAL)

        cycle.period(0) shouldBe period("2028-02-29", "2029-02-28")
        cycle.period(4) shouldBe period("2032-02-29", "2033-02-28")
    }

    test("the period containing a date is the one whose half-open range holds it") {
        checkAll(Arb.int(0..2_000), Arb.int(0..800), Arb.enum<BillingInterval>()) { anchorOffset, offset, interval ->
            val anchor = date("2024-01-01").plusDays(anchorOffset.toLong())
            val day = anchor.plusDays(offset.toLong())

            val found = BillingCycle(anchor, interval).periodContaining(day)

            (day in found) shouldBe true
        }
    }

    test("periods are half-open, so neighbours touch without overlapping") {
        val april = period("2026-04-01", "2026-05-01")

        april.days shouldBe 30
        (date("2026-05-01") in april) shouldBe false
        april.overlaps(period("2026-05-01", "2026-06-01")) shouldBe false
        april.overlaps(period("2026-04-30", "2026-05-02")) shouldBe true
        shouldThrow<IllegalArgumentException> { period("2026-04-01", "2026-04-01") }
    }

    test("proration is by unused day and rounds once") {
        val april = period("2026-04-01", "2026-05-01")

        april.prorateFrom(date("2026-04-01"), usd("20.00"), RoundingMode.HALF_UP) shouldBe usd("20.00")
        april.prorateFrom(date("2026-04-16"), usd("20.00"), RoundingMode.HALF_UP) shouldBe usd("10.00")
        // 29/30 of 100.00 is 96.666…; a rounded daily price (3.33) times 29 would give 96.57.
        april.prorateFrom(date("2026-04-02"), usd("100.00"), RoundingMode.HALF_UP) shouldBe usd("96.67")
        shouldThrow<IllegalArgumentException> {
            april.prorateFrom(date("2026-05-01"), usd("20.00"), RoundingMode.HALF_UP)
        }
    }

    test("a prorated amount is never negative nor more than the whole") {
        checkAll(Arb.long(0L..1_000_000L), Arb.int(0..364), Arb.enum<RoundingMode>()) { cents, offset, mode ->
            if (mode != RoundingMode.UNNECESSARY) {
                val year = period("2026-01-01", "2027-01-01")
                val whole = usd(BigDecimal.valueOf(cents, 2).toPlainString())

                val part = year.prorateFrom(date("2026-01-01").plusDays(offset.toLong()), whole, mode)

                part.isNegative shouldBe false
                (part <= whole) shouldBe true
            }
        }
    }

    test("ids reject the separator used to build idempotency keys") {
        shouldThrow<IllegalArgumentException> { SubscriptionId("sub:1") }
        shouldThrow<IllegalArgumentException> { InvoiceId("") }
        shouldThrow<IllegalArgumentException> { ChangeId("x".repeat(65)) }
        SubscriptionId("sub_1.a-b").toString() shouldBe "sub_1.a-b"
    }
})
