package io.github.sidchi.tax.service.metrics

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer

/**
 * Times every call to [delegate] as `tax.provider.calls`, tagged with the provider and the outcome.
 *
 * It wraps the upstream provider *inside* the resilience decorators, so it measures individual attempts: retries
 * show up as extra calls, and an open circuit shows up as no calls at all. Request latency as a client sees it is
 * already covered by Spring's `http.server.requests`. The tags come from closed sets, so cardinality is bounded.
 */
class MeteredTaxProvider(
    private val delegate: TaxProvider,
    private val registry: MeterRegistry,
) : TaxProvider {
    override val id: ProviderId get() = delegate.id

    override fun quote(request: TaxRequest): TaxQuote {
        val sample = Timer.start(registry)
        var outcome = "error"
        try {
            return delegate.quote(request).also { outcome = "success" }
        } catch (e: TaxProviderException) {
            outcome = outcomeOf(e)
            throw e
        } finally {
            sample.stop(registry.timer(NAME, "provider", id.value, "outcome", outcome))
        }
    }

    private fun outcomeOf(e: TaxProviderException): String = when (e) {
        is TaxProviderException.Unavailable -> "unavailable"
        is TaxProviderException.InvalidResponse -> "invalid_response"
        is TaxProviderException.Rejected -> "rejected"
        is TaxProviderException.UnsupportedAddress -> "unsupported_address"
        is TaxProviderException.RateNotAvailable -> "rate_not_available"
    }

    /** Meter names. */
    companion object {
        /** Timer of upstream provider attempts. */
        const val NAME = "tax.provider.calls"
    }
}
