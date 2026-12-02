package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.domain.ProductTaxCode

/**
 * Maps the engine's provider-neutral [ProductTaxCode]s to the provider's product classes.
 *
 * Codes are matched hierarchically on `.`, like the rule table: if `DIGITAL.EBOOK` has no entry of its own but
 * `DIGITAL` does, `DIGITAL`'s class is used. A code with no entry at any level is *not* sent as-is or defaulted: a
 * provider that does not recognize a product class typically taxes it as general tangible goods, which silently
 * overcharges exempt products and undercharges ones with a higher rate. The adapter rejects such a request instead.
 */
public class ProductClassMapping(
    mappings: Map<ProductTaxCode, String>,
) {
    private val classes: Map<ProductTaxCode, String> = mappings.toMap()

    init {
        require(classes.isNotEmpty()) { "A product class mapping needs at least one entry" }
        val blank = classes.filterValues { it.isBlank() }.keys
        require(blank.isEmpty()) { "Product classes must not be blank, but are for $blank" }
    }

    /** The provider product class for [code], from the most specific mapped ancestor, or null when none is mapped. */
    public fun productClassFor(code: ProductTaxCode): String? =
        generateSequence(code.value) { it.substringBeforeLast('.', missingDelimiterValue = "").ifEmpty { null } }
            .firstNotNullOfOrNull { classes[ProductTaxCode(it)] }

    override fun toString(): String = "ProductClassMapping($classes)"
}
