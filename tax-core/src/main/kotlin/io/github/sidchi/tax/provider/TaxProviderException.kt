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

    /**
     * The provider could not be reached or did not answer usefully in time: a timeout, a connection failure,
     * throttling, a server error or failed authentication. The request itself may be fine, so retrying later or
     * falling back to another provider can help.
     */
    public class Unavailable(
        providerId: ProviderId,
        /** What went wrong, safe to log (no request data). */
        public val reason: String,
        cause: Throwable? = null,
    ) : TaxProviderException(providerId, "Provider $providerId is unavailable: $reason", cause)

    /**
     * The provider, or the adapter in front of it, refused the request as invalid, e.g. an address the provider
     * cannot resolve or a product with no mapping to the provider's product classes. Retrying the same request
     * against the same provider will not help.
     */
    public class Rejected(
        providerId: ProviderId,
        /** Why, safe to log (no street address). */
        public val reason: String,
    ) : TaxProviderException(providerId, "Provider $providerId rejected the request: $reason")

    /**
     * The provider answered, but the answer cannot be trusted: malformed, missing lines, or tax amounts that disagree
     * with the rates it reported. It is treated as a failure and never repaired, so a bad response cannot turn into
     * a wrong invoice.
     */
    public class InvalidResponse(
        providerId: ProviderId,
        /** What was wrong with the response, safe to log. */
        public val reason: String,
        cause: Throwable? = null,
    ) : TaxProviderException(providerId, "Provider $providerId returned an unusable response: $reason", cause)
}

/** Country, region and postal code only, e.g. `US/WA/98000`, so the location is safe to log. */
private fun Address.coarseLocation(): String = listOfNotNull(country.value, region, postalCode).joinToString("/")
