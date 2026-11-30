package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxRate
import java.time.LocalDate

/**
 * A small **sample** rule table for demos and tests.
 *
 * **Not authoritative tax data.** The rates are rounded, illustrative snapshots chosen to exercise the engine
 * (stacked local levies, a rate change, product exemptions, reduced and zero rates), the local jurisdictions are
 * invented, and real taxability rules are far more detailed. Do not use it to charge anyone.
 *
 * Coverage:
 * - **US-WA**: state rate on everything, plus an invented city levy on ZIP codes starting `980` whose rate changes
 *   on 2026-04-01.
 * - **US-CA**: state rate plus an invented district levy on ZIP codes starting `900`; `SAAS` is exempt at both.
 * - **US-OR**: covered, but taxes nothing (no general sales tax).
 * - **DE, FR, IE** (country-level VAT): standard rate, reduced or zero rate on `DIGITAL.EBOOK` and `FOOD`, and
 *   `FINANCIAL` services exempt.
 *
 * Product tax codes used: `GENERAL`, `SAAS`, `DIGITAL.EBOOK` (and any code under it), `FOOD`, `FINANCIAL`.
 */
public object SampleRuleTable {
    /** Product tax codes the sample table has rules for. */
    public object Codes {
        /** Tangible goods with no special treatment. */
        public val GENERAL: ProductTaxCode = ProductTaxCode("GENERAL")

        /** Software as a service. */
        public val SAAS: ProductTaxCode = ProductTaxCode("SAAS")

        /** Electronically supplied books; sub-codes such as `DIGITAL.EBOOK.AUDIO` inherit its treatment. */
        public val EBOOK: ProductTaxCode = ProductTaxCode("DIGITAL.EBOOK")

        /** Food for home consumption. */
        public val FOOD: ProductTaxCode = ProductTaxCode("FOOD")

        /** Financial services such as advice or payment processing. */
        public val FINANCIAL: ProductTaxCode = ProductTaxCode("FINANCIAL")
    }

    /** Date from which the sample's open-ended rates apply. */
    public val SAMPLE_START: LocalDate = LocalDate.of(2020, 1, 1)

    /** Date on which the sample WA city levy changes from 3.6% to 3.7%. */
    public val WA_CITY_RATE_CHANGE: LocalDate = LocalDate.of(2026, 4, 1)

    private val US = CountryCode.US

    /** The sample table. */
    public val TABLE: RuleTable = RuleTable(
        listOf(
            rule(
                Jurisdiction(US, JurisdictionLevel.STATE, "US-WA", "Washington (sample)"),
                AddressMatcher(US, region = "WA"),
                "6.5",
            ),
            JurisdictionRule(
                jurisdiction = Jurisdiction(US, JurisdictionLevel.CITY, "US-WA-SAMPLE-CITY", "Sample City, WA"),
                appliesTo = AddressMatcher(US, region = "WA", postalCodePrefixes = setOf("980")),
                standardRates = listOf(
                    DatedRate(TaxRate.ofPercent("3.6"), SAMPLE_START, WA_CITY_RATE_CHANGE),
                    DatedRate(TaxRate.ofPercent("3.7"), WA_CITY_RATE_CHANGE),
                ),
            ),
            rule(
                Jurisdiction(US, JurisdictionLevel.STATE, "US-CA", "California (sample)"),
                AddressMatcher(US, region = "CA"),
                "7.25",
                mapOf(Codes.SAAS to Taxability.Exempt),
            ),
            rule(
                Jurisdiction(US, JurisdictionLevel.DISTRICT, "US-CA-SAMPLE-DISTRICT", "Sample District, CA"),
                AddressMatcher(US, region = "CA", postalCodePrefixes = setOf("900")),
                "2.25",
                mapOf(Codes.SAAS to Taxability.Exempt),
            ),
            JurisdictionRule(
                jurisdiction = Jurisdiction(US, JurisdictionLevel.STATE, "US-OR", "Oregon (sample)"),
                appliesTo = AddressMatcher(US, region = "OR"),
                standardRates = emptyList(),
                defaultTaxability = Taxability.Exempt,
            ),
            vat("DE", "Germany (sample)", "19", reduced = "7"),
            vat("FR", "France (sample)", "20", reduced = "5.5"),
            vat("IE", "Ireland (sample)", "23", reduced = null),
        ),
    )

    private fun rule(
        jurisdiction: Jurisdiction,
        appliesTo: AddressMatcher,
        percent: String,
        taxability: Map<ProductTaxCode, Taxability> = emptyMap(),
    ) = JurisdictionRule(
        jurisdiction = jurisdiction,
        appliesTo = appliesTo,
        standardRates = listOf(DatedRate(TaxRate.ofPercent(percent), SAMPLE_START)),
        taxability = taxability,
    )

    /** Country-level VAT; with no [reduced] rate, e-books and food are zero-rated instead. */
    private fun vat(country: String, name: String, standard: String, reduced: String?): JurisdictionRule {
        val code = CountryCode(country)
        val lowered = reduced?.let { Taxability.Reduced(TaxRate.ofPercent(it)) } ?: Taxability.ZeroRated
        return rule(
            Jurisdiction(code, JurisdictionLevel.COUNTRY, country, name),
            AddressMatcher(code),
            standard,
            mapOf(Codes.EBOOK to lowered, Codes.FOOD to lowered, Codes.FINANCIAL to Taxability.Exempt),
        )
    }
}
