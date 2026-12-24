package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.nexus.NexusFixtures.california
import io.github.sidchi.tax.nexus.NexusFixtures.entry
import io.github.sidchi.tax.nexus.NexusFixtures.jan1
import io.github.sidchi.tax.nexus.NexusFixtures.usd
import io.github.sidchi.tax.nexus.NexusFixtures.washington
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate
import java.util.Currency

class RegistrationNexusPolicySpec : FunSpec({
    val today = LocalDate.of(2026, 6, 30)
    lateinit var ledger: InMemorySalesActivityLedger
    lateinit var policy: RegistrationNexusPolicy

    beforeTest {
        ledger = InMemorySalesActivityLedger(Currency.getInstance("USD"))
        policy = RegistrationNexusPolicy(
            registrations = RegistrationTable(listOf(Registration(washington, jan1))),
            thresholds = mapOf(california to EconomicThreshold(usd("500000.00"), 200)),
            ledger = ledger,
        )
    }

    test("a registered jurisdiction is collected") {
        policy.decide(washington, today).obligation shouldBe Obligation.REGISTERED
    }

    test("registration takes effect on its start date") {
        policy.decide(washington, jan1.minusDays(1)).obligation shouldBe Obligation.NOT_REGISTERED
        policy.decide(washington, jan1).obligation shouldBe Obligation.REGISTERED
    }

    test("an unregistered jurisdiction with a threshold is not collected while sales are below it") {
        ledger.record(entry("t1", LocalDate.of(2026, 5, 1), "499999.99"))

        policy.decide(california, today).obligation shouldBe Obligation.BELOW_THRESHOLD
    }

    test("crossing the sales threshold creates the obligation") {
        ledger.record(entry("t1", LocalDate.of(2026, 5, 1), "499999.99"))
        ledger.record(entry("t2", LocalDate.of(2026, 6, 1), "0.01"))

        policy.decide(california, today).obligation shouldBe Obligation.THRESHOLD_EXCEEDED
    }

    test("crossing the transaction threshold creates the obligation") {
        (1..200).forEach { ledger.record(entry("t$it", LocalDate.of(2026, 5, 1), "1.00")) }

        policy.decide(california, today).obligation shouldBe Obligation.THRESHOLD_EXCEEDED
    }

    test("old sales age out of the window and the obligation lapses with them") {
        ledger.record(entry("big", LocalDate.of(2025, 7, 1), "600000.00"))

        policy.decide(california, LocalDate.of(2026, 6, 30)).obligation shouldBe Obligation.THRESHOLD_EXCEEDED
        // The sale is exactly one year old on 2026-07-01, which is outside the (exclusive) window start.
        policy.decide(california, LocalDate.of(2026, 7, 1)).obligation shouldBe Obligation.BELOW_THRESHOLD
    }

    test("a jurisdiction with neither a registration nor a threshold is not registered") {
        val elsewhere = california.copy(code = "US-NV", name = "Nevada (sample)")

        policy.decide(elsewhere, today).obligation shouldBe Obligation.NOT_REGISTERED
    }

    test("a registration wins over a threshold") {
        val both = RegistrationNexusPolicy(
            RegistrationTable(listOf(Registration(california, jan1))),
            mapOf(california to EconomicThreshold(usd("500000.00"), null)),
            ledger,
        )

        both.decide(california, today).obligation shouldBe Obligation.REGISTERED
    }

    test("only the collecting obligations say so") {
        Obligation.entries.filter { it.collects } shouldBe listOf(Obligation.REGISTERED, Obligation.THRESHOLD_EXCEEDED)
    }
})
