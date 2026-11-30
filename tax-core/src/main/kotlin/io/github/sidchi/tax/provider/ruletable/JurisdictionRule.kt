package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxRate
import java.time.LocalDate

/**
 * Which addresses a [JurisdictionRule] applies to: a [country], optionally narrowed to a [region] (state or
 * province) and to postal codes starting with one of [postalCodePrefixes].
 *
 * Prefix matching is a deliberate simplification. Real US local boundaries do not follow ZIP codes (one ZIP can span
 * several cities), which is why production engines geocode to rooftop level; a sample table only needs to show that
 * local levies stack on top of state ones.
 */
public data class AddressMatcher(
    /** The country the address must be in. */
    public val country: CountryCode,
    /** Region code the address must have (compared case-insensitively), or null for the whole country. */
    public val region: String? = null,
    /** Postal-code prefixes, any of which matches; empty means every postal code, including none. */
    public val postalCodePrefixes: Set<String> = emptySet(),
) {
    init {
        require(region == null || region.isNotBlank()) { "Matcher region must be null rather than blank" }
        require(postalCodePrefixes.none { it.isBlank() }) { "Postal-code prefixes must not be blank" }
    }

    /** True when [address] falls inside this matcher. */
    public fun matches(address: Address): Boolean {
        val postalCode = address.postalCode?.replace(" ", "")?.uppercase()
        return address.country == country &&
            (region == null || region.equals(address.region, ignoreCase = true)) &&
            (postalCodePrefixes.isEmpty() || postalCodePrefixes.any { postalCode?.startsWith(it.uppercase()) == true })
    }
}

/**
 * A [rate] in effect from [effectiveFrom] (inclusive) until [effectiveUntil] (exclusive), or indefinitely when
 * [effectiveUntil] is null.
 *
 * The half-open interval means a rate change is written as one rate ending on the same day the next one starts, with
 * no gap and no overlap.
 */
public data class DatedRate(
    /** The rate. */
    public val rate: TaxRate,
    /** First day the rate applies. */
    public val effectiveFrom: LocalDate,
    /** First day the rate no longer applies, or null if it has no end date yet. */
    public val effectiveUntil: LocalDate? = null,
) {
    init {
        require(effectiveUntil == null || effectiveUntil > effectiveFrom) {
            "Rate $rate must end after it starts: $effectiveFrom until $effectiveUntil"
        }
    }

    /** True when the rate applies to a transaction dated [date]. */
    public fun isEffectiveOn(date: LocalDate): Boolean =
        date >= effectiveFrom && (effectiveUntil == null || date < effectiveUntil)
}

/**
 * Everything the rule table knows about one [jurisdiction]: where it applies, its standard rate over time, and how it
 * treats particular products.
 *
 * Product taxability is looked up hierarchically on `.`-separated tax codes: for `DIGITAL.EBOOK.AUDIO` the rule
 * tries `DIGITAL.EBOOK.AUDIO`, then `DIGITAL.EBOOK`, then `DIGITAL`, and finally falls back to [defaultTaxability].
 * That lets a table say "e-books are reduced-rate" once instead of listing every kind of e-book.
 */
public data class JurisdictionRule(
    /** The taxing authority. */
    public val jurisdiction: Jurisdiction,
    /** The addresses it taxes; must be in the jurisdiction's country. */
    public val appliesTo: AddressMatcher,
    /** Standard rate over time; periods must not overlap. May be empty for a jurisdiction that taxes nothing. */
    public val standardRates: List<DatedRate>,
    /** Product-specific treatment, keyed by tax code (or a `.`-separated prefix of one). */
    public val taxability: Map<ProductTaxCode, Taxability> = emptyMap(),
    /** Treatment of products with no entry in [taxability]. */
    public val defaultTaxability: Taxability = Taxability.Standard,
) {
    init {
        require(appliesTo.country == jurisdiction.country) {
            "Rule for ${jurisdiction.code} (${jurisdiction.country}) cannot apply to addresses in ${appliesTo.country}"
        }
        standardRates.sortedBy { it.effectiveFrom }.zipWithNext().forEach { (earlier, later) ->
            val end = earlier.effectiveUntil
            require(end != null && end <= later.effectiveFrom) {
                "Standard rates for ${jurisdiction.code} overlap: $earlier and $later"
            }
        }
    }

    /** How this jurisdiction treats products with tax code [code], using the hierarchical lookup described above. */
    public fun taxabilityOf(code: ProductTaxCode): Taxability =
        generateSequence(code.value) { it.substringBeforeLast('.', missingDelimiterValue = "").ifEmpty { null } }
            .firstNotNullOfOrNull { taxability[ProductTaxCode(it)] }
            ?: defaultTaxability

    /** The standard rate in effect on [date], or null if the table has none for that date. */
    public fun standardRateOn(date: LocalDate): TaxRate? = standardRates.firstOrNull { it.isEffectiveOn(date) }?.rate
}
