package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxRate
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.LocalDate

/** Validation and lookup rules of the rule-table model. Jurisdictions and rates are synthetic samples. */
class RuleTableSpec : FunSpec({
    val us = SampleData.US
    val jan1: LocalDate = LocalDate.of(2026, 1, 1)
    val jul1: LocalDate = LocalDate.of(2026, 7, 1)
    val state = Jurisdiction(us, JurisdictionLevel.STATE, "ST", "Sample State")

    fun rate(percent: String, from: LocalDate, until: LocalDate? = null) =
        DatedRate(TaxRate.ofPercent(percent), from, until)

    fun stateRule(rates: List<DatedRate> = listOf(rate("5", jan1))) =
        JurisdictionRule(state, AddressMatcher(us, region = "WA"), rates)

    context("AddressMatcher") {
        val wa = SampleData.usAddress // WA 98000

        test("matches on country, region (case-insensitively) and postal-code prefix") {
            AddressMatcher(us).matches(wa).shouldBeTrue()
            AddressMatcher(us, region = "wa").matches(wa).shouldBeTrue()
            AddressMatcher(us, region = "CA").matches(wa).shouldBeFalse()
            AddressMatcher(us, postalCodePrefixes = setOf("97", "980")).matches(wa).shouldBeTrue()
            AddressMatcher(us, postalCodePrefixes = setOf("981")).matches(wa).shouldBeFalse()
            AddressMatcher(SampleData.DE).matches(wa).shouldBeFalse()
        }

        test("ignores spaces and case in postal codes") {
            val spaced = Address("1 Sample Street", "Sampleford", null, "d02 ab12", SampleData.IE)
            AddressMatcher(SampleData.IE, postalCodePrefixes = setOf("D02AB")).matches(spaced).shouldBeTrue()
        }

        test("an address without a postal code never matches a postal-code prefix") {
            AddressMatcher(SampleData.IE, postalCodePrefixes = setOf("D02")).matches(SampleData.ieAddress)
                .shouldBeFalse()
        }

        test("rejects blank region and prefixes") {
            shouldThrow<IllegalArgumentException> { AddressMatcher(us, region = " ") }
            shouldThrow<IllegalArgumentException> { AddressMatcher(us, postalCodePrefixes = setOf("")) }
        }
    }

    context("DatedRate") {
        test("is effective from its start date up to, but not including, its end date") {
            val half = rate("5", jan1, jul1)
            half.isEffectiveOn(jan1.minusDays(1)).shouldBeFalse()
            half.isEffectiveOn(jan1).shouldBeTrue()
            half.isEffectiveOn(jul1.minusDays(1)).shouldBeTrue()
            half.isEffectiveOn(jul1).shouldBeFalse()
            rate("5", jan1).isEffectiveOn(LocalDate.of(2099, 12, 31)).shouldBeTrue()
        }

        test("must end after it starts") {
            shouldThrow<IllegalArgumentException> { rate("5", jan1, jan1) }
        }
    }

    context("JurisdictionRule") {
        test("picks the standard rate in effect on the date, in any declaration order") {
            val rule = stateRule(listOf(rate("6", jul1), rate("5", jan1, jul1)))
            rule.standardRateOn(jan1) shouldBe TaxRate.ofPercent("5")
            rule.standardRateOn(jul1) shouldBe TaxRate.ofPercent("6")
            rule.standardRateOn(jan1.minusDays(1)).shouldBeNull()
        }

        test("rejects overlapping rate periods, including an open-ended one followed by another") {
            shouldThrow<IllegalArgumentException> {
                stateRule(listOf(rate("5", jan1, jul1.plusDays(1)), rate("6", jul1)))
            }.message shouldContain "overlap"
            shouldThrow<IllegalArgumentException> { stateRule(listOf(rate("5", jan1), rate("6", jul1))) }
        }

        test("rejects a matcher in another country") {
            shouldThrow<IllegalArgumentException> {
                JurisdictionRule(state, AddressMatcher(SampleData.DE), emptyList())
            }
        }

        test("looks up taxability from the most specific tax code prefix, then the default") {
            val ebook = Taxability.Reduced(TaxRate.ofPercent("7"))
            val rule = stateRule().copy(
                taxability = mapOf(
                    ProductTaxCode("DIGITAL.EBOOK") to ebook,
                    ProductTaxCode("DIGITAL.EBOOK.KIDS") to Taxability.ZeroRated,
                ),
                defaultTaxability = Taxability.Exempt,
            )
            rule.taxabilityOf(ProductTaxCode("DIGITAL.EBOOK.AUDIO")) shouldBe ebook
            rule.taxabilityOf(ProductTaxCode("DIGITAL.EBOOK.KIDS")) shouldBe Taxability.ZeroRated
            rule.taxabilityOf(ProductTaxCode("DIGITAL.EBOOK.KIDS.AUDIO")) shouldBe Taxability.ZeroRated
            rule.taxabilityOf(ProductTaxCode("DIGITAL")) shouldBe Taxability.Exempt
            // Only '.' separates levels: DIGITAL-EBOOK is a different code, not a child of DIGITAL.
            rule.taxabilityOf(ProductTaxCode("DIGITAL-EBOOK")) shouldBe Taxability.Exempt
        }

        test("a reduced rate of zero is rejected in favor of an explicit zero rating") {
            shouldThrow<IllegalArgumentException> { Taxability.Reduced(TaxRate.ZERO) }
        }
    }

    context("RuleTable") {
        test("allows one rule per jurisdiction") {
            shouldThrow<IllegalArgumentException> { RuleTable(listOf(stateRule(), stateRule())) }
                .message shouldContain "ST"
        }

        test("returns matching rules from the broadest level to the narrowest, whatever the table order") {
            val city = JurisdictionRule(
                Jurisdiction(us, JurisdictionLevel.CITY, "CI", "Sample City"),
                AddressMatcher(us, region = "WA"),
                listOf(rate("2", jan1)),
            )
            val table = RuleTable(listOf(city, stateRule()))
            table.rulesFor(SampleData.usAddress).map { it.jurisdiction.code } shouldContainExactly listOf("ST", "CI")
            table.rulesFor(SampleData.caAddress).shouldBeEmpty()
        }
    }

    context("SampleRuleTable") {
        test("every rule that taxes by default has a standard rate today and after the sample rate change") {
            SampleRuleTable.TABLE.rules
                .filter { it.defaultTaxability == Taxability.Standard }
                .forEach { rule ->
                    rule.standardRateOn(SampleData.defaultDate).shouldNotBeNull()
                    rule.standardRateOn(SampleRuleTable.WA_CITY_RATE_CHANGE).shouldNotBeNull()
                }
        }
    }
})
