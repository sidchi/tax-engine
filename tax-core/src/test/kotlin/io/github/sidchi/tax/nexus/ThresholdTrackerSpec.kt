package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.nexus.NexusFixtures.california
import io.github.sidchi.tax.nexus.NexusFixtures.entry
import io.github.sidchi.tax.nexus.NexusFixtures.jan1
import io.github.sidchi.tax.nexus.NexusFixtures.sampleCity
import io.github.sidchi.tax.nexus.NexusFixtures.usd
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.Currency

class ThresholdTrackerSpec : FunSpec({
    val rule = ThresholdRule(california, EconomicThreshold(usd("250.00"), null))
    val date = jan1.plusMonths(1)

    fun ledger() = InMemorySalesActivityLedger(Currency.getInstance("USD"))

    fun tracker(vararg registrations: Registration) =
        ThresholdTracker(ledger(), RegistrationTable(registrations.toList()), listOf(rule))

    test("only the sale that takes the total over the line reports a crossing") {
        val tracker = tracker()

        tracker.record(entry("a", date, "200.00")).shouldBeNull()
        val crossing = tracker.record(entry("b", date, "50.00")).shouldNotBeNull()
        crossing.activity shouldBe SalesActivity(usd("250.00"), 2)
        crossing.entryKey shouldBe "b"
        tracker.record(entry("c", date, "10.00")).shouldBeNull()
        tracker.record(entry("b", date, "50.00")).shouldBeNull()
    }

    test("falling back under the line and crossing it again is reported again") {
        val tracker = tracker()
        tracker.record(entry("a", date, "300.00")).shouldNotBeNull()

        tracker.record(entry("a-refund", date, "-100.00", transactions = 0)).shouldBeNull()

        tracker.record(entry("b", date, "60.00")).shouldNotBeNull()
    }

    test("a registered seller has nothing to be told") {
        tracker(Registration(california, jan1)).record(entry("a", date, "300.00")).shouldBeNull()
    }

    test("a provider's own jurisdiction id is answered with the sales recorded for its region") {
        val providerState = Jurisdiction(CountryCode.US, JurisdictionLevel.STATE, "53", "Sample State")
        val aliased = ThresholdRule(providerState, EconomicThreshold(usd("250.00"), null), region = "CA")
        val sales = ledger()
        ThresholdTracker(sales, RegistrationTable(emptyList()), listOf(aliased))
            .record(entry("a", date, "300.00")).shouldNotBeNull()
        val policy = RegistrationNexusPolicy(
            registrations = RegistrationTable(emptyList()),
            thresholds = mapOf(providerState to aliased.threshold),
            ledger = DestinationSalesLedger(sales, listOf(aliased)),
        )

        policy.decide(providerState, date).obligation shouldBe Obligation.THRESHOLD_EXCEEDED
    }

    test("rules that could never match a sale are refused") {
        val threshold = EconomicThreshold(null, 200)
        shouldThrow<IllegalArgumentException> { ThresholdRule(sampleCity, threshold) }
        shouldThrow<IllegalArgumentException> { ThresholdRule(california.copy(code = "53"), threshold) }
        shouldThrow<IllegalArgumentException> {
            ThresholdTracker(ledger(), RegistrationTable(emptyList()), listOf(rule, rule))
        }
    }
})
