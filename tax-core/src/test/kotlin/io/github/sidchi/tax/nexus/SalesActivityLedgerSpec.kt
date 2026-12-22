package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.nexus.NexusFixtures.california
import io.github.sidchi.tax.nexus.NexusFixtures.entry
import io.github.sidchi.tax.nexus.NexusFixtures.usd
import io.github.sidchi.tax.nexus.NexusFixtures.washington
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import java.time.LocalDate
import java.util.Currency
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SalesActivityLedgerSpec : FunSpec({
    val asOf = LocalDate.of(2026, 6, 30)
    val dollars = Currency.getInstance("USD")

    test("an empty ledger reports zero activity") {
        InMemorySalesActivityLedger(dollars).trailingTwelveMonths(california, asOf) shouldBe
            SalesActivity(usd("0.00"), 0)
    }

    test("sums sales and counts transactions in one jurisdiction only") {
        val ledger = InMemorySalesActivityLedger(dollars)
        ledger.record(entry("t1", LocalDate.of(2026, 2, 1), "100.00"))
        ledger.record(entry("t2", LocalDate.of(2026, 3, 1), "50.50"))
        ledger.record(entry("t3", LocalDate.of(2026, 3, 1), "999.00", jurisdiction = washington))

        ledger.trailingTwelveMonths(california, asOf) shouldBe SalesActivity(usd("150.50"), 2)
    }

    test("the window is the year ending on the as-of date: exclusive at the start, inclusive at the end") {
        val ledger = InMemorySalesActivityLedger(dollars)
        ledger.record(entry("old", asOf.minusYears(1), "1.00"))
        ledger.record(entry("first", asOf.minusYears(1).plusDays(1), "2.00"))
        ledger.record(entry("last", asOf, "4.00"))
        ledger.record(entry("future", asOf.plusDays(1), "8.00"))

        ledger.trailingTwelveMonths(california, asOf) shouldBe SalesActivity(usd("6.00"), 2)
    }

    test("a refund reduces sales but not the transaction count") {
        val ledger = InMemorySalesActivityLedger(dollars)
        ledger.record(entry("sale", LocalDate.of(2026, 2, 1), "100.00"))
        ledger.record(entry("refund", LocalDate.of(2026, 2, 5), "-40.00", transactions = 0))

        ledger.trailingTwelveMonths(california, asOf) shouldBe SalesActivity(usd("60.00"), 1)
    }

    test("replaying an entry is a no-op, so redelivery cannot double-count") {
        val ledger = InMemorySalesActivityLedger(dollars)
        val sale = entry("t1", LocalDate.of(2026, 2, 1), "100.00")

        ledger.record(sale).shouldBeTrue()
        ledger.record(sale).shouldBeFalse()
        ledger.record(sale.copy(amount = usd("100"))).shouldBeFalse() // same value, different scale

        ledger.trailingTwelveMonths(california, asOf) shouldBe SalesActivity(usd("100.00"), 1)
    }

    test("reusing a key with different content is rejected and changes nothing") {
        val ledger = InMemorySalesActivityLedger(dollars)
        ledger.record(entry("t1", LocalDate.of(2026, 2, 1), "100.00"))

        shouldThrow<IllegalArgumentException> { ledger.record(entry("t1", LocalDate.of(2026, 2, 1), "200.00")) }

        ledger.trailingTwelveMonths(california, asOf).sales shouldBe usd("100.00")
    }

    test("an entry in another currency is rejected") {
        val ledger = InMemorySalesActivityLedger(dollars)

        shouldThrow<IllegalArgumentException> {
            ledger.record(SalesEntry("t1", california, asOf, Money.of("10.00", "EUR")))
        }
    }

    test("concurrent redeliveries of the same entries are counted once") {
        val ledger = InMemorySalesActivityLedger(dollars)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (1..400).map { n ->
                pool.submit(Callable { ledger.record(entry("t${n % 100}", LocalDate.of(2026, 2, 1), "1.00")) })
            }
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        ledger.trailingTwelveMonths(california, asOf) shouldBe SalesActivity(usd("100.00"), 100)
    }
})
