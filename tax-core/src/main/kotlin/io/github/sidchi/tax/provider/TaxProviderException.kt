package io.github.sidchi.tax.provider

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.Jurisdiction
import java.time.LocalDate

/**
 * Why a [TaxProvider] could not quote a request.
 *
 * The hierarchy is sealed so callers (routing, fallback, the HTTP layer) can handle every case exhaustively. Messages
 * name the country, region and postal code of an address but never the street lines, because exception messages end
 * up in logs and the street address is personal data.
 */
public sealed class TaxProviderException(
    /** The provider that failed. */
    public val providerId: ProviderId,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    /**
     * The provider has no rules for the tax address at all, e.g. a country it does not cover. Retrying the same
     * provider will not help; another provider might.
     */
    public class UnsupportedAddress(
        providerId: ProviderId,
        /** The address that could not be sourced. */
        public val address: Address,
    ) : TaxProviderException(providerId, "Provider $providerId has no tax rules for ${address.coarseLocation()}")

    /**
     * The provider knows [jurisdiction] applies but has no rate in effect on [date]: a gap in its data, not a reason
     * to charge zero.
     */
    public class RateNotAvailable(
        providerId: ProviderId,
        /** The jurisdiction that has no rate. */
        public val jurisdiction: Jurisdiction,
        /** The transaction date that falls in the gap. */
        public val date: LocalDate,
    ) : TaxProviderException(
        providerId,
        "Provider $providerId has no rate for ${jurisdiction.level} ${jurisdiction.code} in effect on $date",
    )
}

/** Country, region and postal code only, e.g. `US/WA/98000`, so the location is safe to log. */
private fun Address.coarseLocation(): String = listOfNotNull(country.value, region, postalCode).joinToString("/")
