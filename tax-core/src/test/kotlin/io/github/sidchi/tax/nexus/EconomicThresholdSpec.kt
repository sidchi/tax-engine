package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.nexus.NexusFixtures.usd
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue

class EconomicThresholdSpec : FunSpec({
    val both = EconomicThreshold(usd("100000.00"), 200)

    test("reaching the sales amount is enough") {
        both.isMetBy(SalesActivity(usd("100000.00"), 3)).shouldBeTrue()
    }

    test("reaching the transaction count is enough") {
        both.isMetBy(SalesActivity(usd("10.00"), 200)).shouldBeTrue()
    }

    test("below both figures is not nexus") {
        both.isMetBy(SalesActivity(usd("99999.99"), 199)).shouldBeFalse()
    }

    test("a threshold that must be exceeded is not met by exactly reaching it") {
        val exceeds = EconomicThreshold(usd("100000.00"), 200, inclusive = false)

        exceeds.isMetBy(SalesActivity(usd("100000.00"), 200)).shouldBeFalse()
        exceeds.isMetBy(SalesActivity(usd("100000.01"), 0)).shouldBeTrue()
        exceeds.isMetBy(SalesActivity(usd("0.00"), 201)).shouldBeTrue()
    }

    test("a sales-only threshold ignores the count, and a count-only threshold ignores sales") {
        EconomicThreshold(usd("500.00"), null).isMetBy(SalesActivity(usd("1.00"), 10_000)).shouldBeFalse()
        EconomicThreshold(null, 5).isMetBy(SalesActivity(usd("999999.00"), 4)).shouldBeFalse()
    }

    test("activity in another currency is an error, not a silent comparison") {
        shouldThrow<IllegalArgumentException> {
            both.isMetBy(SalesActivity(Money.of("500000.00", "EUR"), 1))
        }
    }

    test("a threshold needs at least one positive figure") {
        shouldThrow<IllegalArgumentException> { EconomicThreshold(null, null) }
        shouldThrow<IllegalArgumentException> { EconomicThreshold(usd("0.00"), null) }
        shouldThrow<IllegalArgumentException> { EconomicThreshold(null, 0) }
    }
})
