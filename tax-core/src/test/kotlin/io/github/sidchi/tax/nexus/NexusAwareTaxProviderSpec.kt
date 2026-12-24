package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.request
import io.github.sidchi.tax.SampleData.usAddress
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.RoundingLevel
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.nexus.NexusFixtures.jan1
import io.github.sidchi.tax.nexus.NexusFixtures.sampleCity
import io.github.sidchi.tax.nexus.NexusFixtures.usd
import io.github.sidchi.tax.nexus.NexusFixtures.washington
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.ruletable.RuleTable
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.math.RoundingMode
import java.util.Currency

/** Sample WA address 98000 owes state 6.5% and the invented city levy (3.6% in January 2026). */
class NexusAwareTaxProviderSpec : FunSpec({
    val rules = RuleTableProvider(SampleRuleTable.TABLE)

    fun policyFor(vararg registered: Jurisdiction): NexusPolicy = RegistrationNexusPolicy(
        registrations = RegistrationTable(registered.map { Registration(it, jan1) }),
        thresholds = emptyMap(),
        ledger = InMemorySalesActivityLedger(Currency.getInstance("USD")),
    )

    fun provider(vararg registered: Jurisdiction): NexusAwareTaxProvider =
        NexusAwareTaxProvider(rules, policyFor(*registered))

    val checkout = request(listOf(line("seat", "100.00"), line("addon", "19.99")), shipTo = usAddress)

    test("when the seller collects everywhere the delegate's quote is returned untouched") {
        val delegate = object : TaxProvider by rules {
            var last: TaxQuote? = null

            override fun quote(request: TaxRequest): TaxQuote = rules.quote(request).also { last = it }
        }

        val result = NexusAwareTaxProvider(delegate, policyFor(washington, sampleCity)).assess(checkout)

        result.quote shouldBeSameInstanceAs delegate.last
        result.notCollected shouldBe emptyList()
    }

    test("a levy from a jurisdiction without nexus is removed and explained") {
        val result = provider(washington).assess(checkout)

        result.quote.jurisdictions.map { it.levy.jurisdiction } shouldBe listOf(washington)
        result.quote.totalTax shouldBe usd("7.80") // 6.5% of 100.00 = 6.50, of 19.99 = 1.29935 -> 1.30 per line
        result.notCollected.map { it.jurisdiction } shouldBe listOf(sampleCity)
        result.notCollected.single().obligation shouldBe Obligation.NOT_REGISTERED
    }

    test("the filtered quote equals what a provider that only knew the collected jurisdictions would quote") {
        val stateOnly = RuleTableProvider(
            RuleTable(SampleRuleTable.TABLE.rules.filter { it.jurisdiction == washington }),
        )

        provider(washington).quote(checkout) shouldBe stateOnly.quote(checkout)
    }

    test("a seller with no nexus anywhere gets a valid, tax-free quote") {
        val result = provider().assess(checkout)

        result.quote.totalTax shouldBe usd("0.00")
        result.quote.lines.all { it.jurisdictions.isEmpty() }.shouldBeTrue()
        result.quote.grandTotal shouldBe usd("119.99")
        result.notCollected.size shouldBe 2
    }

    test("tax-inclusive prices keep the customer's price and re-extract tax at the remaining rate") {
        val inclusive = request(listOf(line("seat", "100.00")), pricingMode = PricingMode.TAX_INCLUSIVE)

        val quote = provider(washington).quote(inclusive)

        // 100.00 gross at 6.5% alone: 100 * 0.065 / 1.065 = 6.10; the combined 10.1% rate would give 9.17.
        quote.totalTax shouldBe usd("6.10")
        quote.grandTotal shouldBe usd("100.00")
    }

    test("per-invoice rounding is applied to the remaining levies only") {
        val perInvoice = RoundingPolicy(RoundingLevel.PER_INVOICE, RoundingMode.HALF_UP)
        val lines = listOf(line("a", "0.99"), line("b", "0.99"), line("c", "0.99"))
        val checkoutPerInvoice = request(lines, rounding = perInvoice)

        // 2.97 * 6.5% = 0.19305 -> 0.19 once per invoice (per line it would be 3 x 0.06 = 0.18).
        provider(washington).quote(checkoutPerInvoice).totalTax shouldBe usd("0.19")
    }

    test("it reports the delegate's provider id") {
        provider(washington).id shouldBe rules.id
    }
})
