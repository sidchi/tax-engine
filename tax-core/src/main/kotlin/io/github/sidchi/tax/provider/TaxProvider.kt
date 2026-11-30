package io.github.sidchi.tax.provider

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest

/**
 * The provider SPI: something that can quote tax for a [TaxRequest].
 *
 * Implementations decide *which* jurisdictions and rates apply to each line (from a local rule table, a remote tax
 * engine, or cached rates) and should delegate the money math to
 * [io.github.sidchi.tax.calculation.QuoteCalculator], so rounding behaves the same whichever provider answered.
 *
 * Contract:
 * - The returned quote has one [io.github.sidchi.tax.domain.LineTax] per request line, in request order.
 * - A line that owes no tax at the tax address is reported with no jurisdictions; it is never silently dropped.
 * - When the provider cannot produce a correct answer it throws a [TaxProviderException] instead of returning a
 *   partial or zero-tax quote, because an undercharge is the expensive failure in tax.
 * - Quoting has no side effects: nothing is committed to the provider, so a quote can be retried or discarded freely.
 */
public interface TaxProvider {
    /** Stable id used for routing, metrics, audit records and per-provider resilience settings. */
    public val id: ProviderId

    /**
     * Quotes tax for [request].
     *
     * @throws TaxProviderException if the provider cannot quote this request correctly.
     */
    public fun quote(request: TaxRequest): TaxQuote
}
