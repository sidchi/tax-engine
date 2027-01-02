package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import java.util.Locale

/**
 * Where a sale is sourced to, reduced to what threshold tracking needs: country and state or region, never the street.
 *
 * It is taken from the tax address rather than from the levies on a quote, because a sale below a threshold (or an
 * exempt one) carries no levy for that jurisdiction and must still count towards it.
 */
public data class SaleDestination(
    /** The destination country. */
    public val country: CountryCode,
    /** State or region code in upper case, e.g. `WA`; null where the country has none. */
    public val region: String? = null,
) {
    init {
        require(region == null || region.isNotBlank()) { "Region must be null rather than blank" }
    }

    /**
     * The jurisdictions a sale here counts towards, country first. Their codes are the engine's own (`US`, `US-WA`),
     * whatever a provider calls the same authority.
     */
    public val jurisdictions: List<Jurisdiction>
        get() = listOfNotNull(
            Jurisdiction(country, JurisdictionLevel.COUNTRY, country.value, country.value),
            region?.let {
                val code = "${country.value}-$it"
                Jurisdiction(country, JurisdictionLevel.STATE, code, code)
            },
        )

    /** Factories. */
    public companion object {
        /** The destination of a sale taxed at [address]. */
        public fun of(address: Address): SaleDestination =
            SaleDestination(address.country, address.region?.uppercase(Locale.ROOT))
    }
}

/** What nexus knew about a transaction when it was quoted; stored with it so the answer never changes afterwards. */
public data class NexusAssessment(
    /** Where the sale is sourced to. */
    public val destination: SaleDestination,
    /** One decision per jurisdiction the provider levied; empty when nexus filtering is off. */
    public val decisions: List<NexusDecision> = emptyList(),
)
