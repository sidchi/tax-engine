package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.request
import io.github.sidchi.tax.domain.PricingMode.TAX_INCLUSIVE
import io.github.sidchi.tax.domain.RoundingLevel.PER_INVOICE
import io.github.sidchi.tax.domain.RoundingLevel.PER_LINE
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.golden.Golden
import io.github.sidchi.tax.golden.QuoteRenderer
import io.kotest.core.spec.style.FunSpec
import java.math.RoundingMode

/**
 * Golden-file tests for the tricky cases: stacked local levies, a rate change, exemptions, zero-rated and reduced
 * VAT, tax-inclusive extraction and per-line vs. per-invoice rounding. Expected output lives in
 * `src/test/resources/golden/rule-table/<case>.txt`. Every rate comes from [SampleRuleTable]: synthetic, not real.
 */
class RuleTableGoldenSpec : FunSpec({
    val provider = RuleTableProvider(SampleRuleTable.TABLE)
    val threeSmallLines = listOf(line("a", "0.99"), line("b", "0.99"), line("c", "0.99"))

    val cases: List<Pair<String, TaxRequest>> = listOf(
        // State + invented city levy stack on one line.
        "wa-saas-stacked" to request(listOf(line("1", "100.00"))),
        // The city levy changes on 2026-04-01; the transaction date picks the rate.
        "wa-city-rate-change" to request(listOf(line("1", "100.00")), date = SampleRuleTable.WA_CITY_RATE_CHANGE),
        // SaaS is exempt in the sample CA rules, goods are not: one invoice, two treatments.
        "ca-saas-exempt-goods-taxable" to request(
            listOf(line("saas", "49.99"), line("goods", "20.00", taxCode = "GENERAL")),
            shipTo = SampleData.caAddress,
        ),
        // Covered address that owes no sales tax: lines are reported as not taxable, not rejected.
        "or-no-sales-tax" to request(listOf(line("1", "100.00", taxCode = "GENERAL")), shipTo = SampleData.orAddress),
        // Tax-inclusive VAT: standard, reduced and exempt lines; prices never move, tax is extracted.
        "de-vat-inclusive-standard-reduced-exempt" to request(
            listOf(
                line("saas", "11.90", currency = "EUR"),
                line("ebook", "10.70", currency = "EUR", taxCode = "DIGITAL.EBOOK"),
                line("advice", "50.00", currency = "EUR", taxCode = "FINANCIAL"),
            ),
            currency = "EUR",
            pricingMode = TAX_INCLUSIVE,
            shipTo = SampleData.deAddress,
        ),
        // Zero-rated is reported as a 0% levy; exempt would not appear at all.
        "ie-ebook-zero-rated" to request(
            listOf(
                line("ebook", "9.99", currency = "EUR", taxCode = "DIGITAL.EBOOK"),
                line("saas", "12.30", currency = "EUR"),
            ),
            currency = "EUR",
            pricingMode = TAX_INCLUSIVE,
            shipTo = SampleData.ieAddress,
        ),
        // DIGITAL.EBOOK.AUDIO has no rule of its own and inherits DIGITAL.EBOOK's reduced rate.
        "fr-ebook-subcode-inherits-reduced-rate" to request(
            listOf(
                line("audiobook", "20.00", currency = "EUR", taxCode = "DIGITAL.EBOOK.AUDIO"),
                line("saas", "100.00", currency = "EUR"),
            ),
            currency = "EUR",
            shipTo = SampleData.frAddress,
        ),
        // Same three lines, two rounding levels: equal total tax, different split between jurisdictions.
        "wa-rounding-per-line" to request(threeSmallLines, rounding = RoundingPolicy(PER_LINE, RoundingMode.HALF_UP)),
        "wa-rounding-per-invoice" to request(
            threeSmallLines,
            rounding = RoundingPolicy(PER_INVOICE, RoundingMode.HALF_UP),
        ),
    )

    cases.forEach { (name, request) ->
        test(name) {
            val quote = provider.quote(request)
            Golden.verify("rule-table/$name.txt", QuoteRenderer.render(name, request, quote))
        }
    }
})
