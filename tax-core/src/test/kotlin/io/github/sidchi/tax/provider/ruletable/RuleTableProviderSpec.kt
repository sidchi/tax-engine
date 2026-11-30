package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.eur
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.request
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.PricingMode.TAX_INCLUSIVE
import io.github.sidchi.tax.domain.TaxRate
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bigDecimal
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.Currency

/** Behavior of [RuleTableProvider] beyond the golden cases. All rates are synthetic samples. */
class RuleTableProviderSpec : FunSpec({
    val provider: TaxProvider = RuleTableProvider(SampleRuleTable.TABLE)

    fun levies(request: TaxRequest) = provider.quote(request).lines.single().jurisdictions.map { it.levy }

    fun levyCodes(request: TaxRequest) = levies(request).map { it.jurisdiction.code }

    test("identifies itself as rule-table unless configured otherwise") {
        provider.id shouldBe ProviderId("rule-table")
        RuleTableProvider(SampleRuleTable.TABLE, ProviderId("rules-eu")).id shouldBe ProviderId("rules-eu")
    }

    test("fails closed for an address no rule covers, without logging the street address") {
        val error = shouldThrow<TaxProviderException.UnsupportedAddress> {
            val yen = line("1", "1000", currency = "JPY")
            provider.quote(request(listOf(yen), "JPY", shipTo = SampleData.jpAddress))
        }
        error.providerId shouldBe RuleTableProvider.DEFAULT_ID
        error.message shouldContain "JP/100-0001"
        error.message shouldNotContain SampleData.jpAddress.line1
    }

    test("applies local levies only inside their postal-code area") {
        levyCodes(request(listOf(line("1", "10.00")))) shouldContainExactly listOf("US-WA", "US-WA-SAMPLE-CITY")
        levyCodes(request(listOf(line("1", "10.00")), shipTo = SampleData.waOutsideCityAddress)) shouldContainExactly
            listOf("US-WA")
    }

    test("uses the rate in effect on the transaction date, switching on the change date") {
        fun cityRate(date: LocalDate) =
            levies(request(listOf(line("1", "10.00")), date = date)).single {
                it.jurisdiction.level == JurisdictionLevel.CITY
            }.rate

        cityRate(SampleRuleTable.WA_CITY_RATE_CHANGE.minusDays(1)) shouldBe TaxRate.ofPercent("3.6")
        cityRate(SampleRuleTable.WA_CITY_RATE_CHANGE) shouldBe TaxRate.ofPercent("3.7")
    }

    test("sources tax from the bill-to address when there is no ship-to, as for digital subscriptions") {
        val digital = TaxRequest(
            currency = Currency.getInstance("EUR"),
            transactionDate = SampleData.defaultDate,
            lines = listOf(line("1", "100.00", currency = "EUR")),
            shipTo = null,
            billTo = SampleData.frAddress,
        )
        provider.quote(digital).totalTax shouldBe eur("20.00")
    }

    test("ship-to wins over bill-to") {
        val shipped = TaxRequest(
            currency = Currency.getInstance("USD"),
            transactionDate = SampleData.defaultDate,
            lines = listOf(line("1", "100.00", taxCode = "GENERAL")),
            shipTo = SampleData.orAddress,
            billTo = SampleData.caAddress,
        )
        provider.quote(shipped).totalTax shouldBe usd("0.00")
    }

    test("reports an exempt line with no jurisdictions rather than dropping it") {
        val advice = line("advice", "50.00", currency = "EUR", taxCode = "FINANCIAL")
        val quote = provider.quote(request(listOf(advice), "EUR", shipTo = SampleData.deAddress))
        quote.lines.single().jurisdictions.shouldBeEmpty()
        quote.lines.single().total shouldBe eur("50.00")
    }

    test("a gap in a jurisdiction's rate history is an error, not zero tax") {
        val state = Jurisdiction(SampleData.US, JurisdictionLevel.STATE, "US-WA", "Sample")
        val table = RuleTable(
            listOf(
                JurisdictionRule(
                    jurisdiction = state,
                    appliesTo = AddressMatcher(SampleData.US, region = "WA"),
                    standardRates = listOf(DatedRate(TaxRate.ofPercent("6"), LocalDate.of(2027, 1, 1))),
                ),
            ),
        )
        val error = shouldThrow<TaxProviderException.RateNotAvailable> {
            RuleTableProvider(table).quote(request(listOf(line("1", "10.00"))))
        }
        error.jurisdiction shouldBe state
        error.date shouldBe SampleData.defaultDate
    }

    test("a rate gap does not matter for products the jurisdiction exempts") {
        val table = RuleTable(
            listOf(
                JurisdictionRule(
                    jurisdiction = Jurisdiction(SampleData.US, JurisdictionLevel.STATE, "US-WA", "Sample"),
                    appliesTo = AddressMatcher(SampleData.US, region = "WA"),
                    standardRates = emptyList(),
                    taxability = mapOf(SampleRuleTable.Codes.SAAS to Taxability.Exempt),
                ),
            ),
        )
        RuleTableProvider(table).quote(request(listOf(line("1", "10.00")))).totalTax shouldBe usd("0.00")
    }

    test("tax-inclusive prices never change, whatever the product's VAT treatment") {
        val amounts = Arb.bigDecimal(BigDecimal("0.01"), BigDecimal("5000")).map { it.setScale(2, RoundingMode.DOWN) }
        val codes = Arb.element("SAAS", "DIGITAL.EBOOK", "FOOD", "FINANCIAL", "GENERAL")
        val addresses = Arb.element(SampleData.deAddress, SampleData.frAddress, SampleData.ieAddress)
        checkAll(amounts, codes, addresses) { amount, code, address ->
            val price = amount.toPlainString()
            val quote = provider.quote(
                request(
                    listOf(line("1", price, currency = "EUR", taxCode = code)),
                    currency = "EUR",
                    pricingMode = TAX_INCLUSIVE,
                    shipTo = address,
                ),
            )
            quote.grandTotal shouldBe eur(price)
        }
    }
})
