package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider

/** A quote after nexus filtering, with the decision made for every jurisdiction the provider levied. */
public data class NexusQuote(
    /** The quote with levies from jurisdictions the seller need not collect for removed. */
    public val quote: TaxQuote,
    /** One decision per jurisdiction in the provider's answer, in order of first appearance. */
    public val decisions: List<NexusDecision>,
) {
    /** The decisions that removed a levy: the answer to "why wasn't I charged tax in X?". */
    public val notCollected: List<NexusDecision> get() = decisions.filterNot { it.collects }
}

/**
 * A [TaxProvider] decorator that keeps only the levies the seller has nexus for.
 *
 * The delegate answers "what would be owed here"; the [policy] answers "does the seller collect it". Removed levies
 * are not subtracted from the delegate's amounts. The quote is recalculated by [QuoteCalculator] from the remaining
 * rates, so rounding, per-invoice allocation and tax-inclusive extraction come out exactly as if the provider had
 * only ever known those jurisdictions. That matters for tax-inclusive prices: the customer's price is fixed, so
 * dropping a levy changes how much of it is tax, and the split must be re-extracted at the combined rate that
 * remains, not patched.
 *
 * When every levy is kept the delegate's quote is returned untouched. When every levy is dropped the quote is valid
 * and carries no tax; the decisions say why. An [TaxQuote.estimated] quote stays estimated.
 */
public class NexusAwareTaxProvider(
    private val delegate: TaxProvider,
    private val policy: NexusPolicy,
) : TaxProvider {
    override val id: ProviderId get() = delegate.id

    override fun quote(request: TaxRequest): TaxQuote = assess(request).quote

    /** Quotes [request] and returns the filtered quote together with the nexus decisions behind it. */
    public fun assess(request: TaxRequest): NexusQuote {
        val quoted = delegate.quote(request)
        val decisions = quoted.jurisdictions
            .map { it.levy.jurisdiction }
            .distinctBy { it.key() }
            .map { policy.decide(it, request.transactionDate) }
        val collected = decisions.filter { it.collects }.map { it.jurisdiction.key() }.toSet()
        if (collected.size == decisions.size) {
            return NexusQuote(quoted, decisions)
        }
        val rates = quoted.lines.associate { line ->
            line.lineId to line.jurisdictions.map { it.levy }.filter { it.jurisdiction.key() in collected }
        }
        val filtered = QuoteCalculator.calculate(request, rates).copy(estimated = quoted.estimated)
        return NexusQuote(filtered, decisions)
    }
}

/**
 * Quotes [request] and reports the nexus decisions, which are empty for a provider that does no nexus filtering. Lets
 * callers keep the explanation without knowing how their provider is wired.
 */
public fun TaxProvider.assess(request: TaxRequest): NexusQuote =
    if (this is NexusAwareTaxProvider) assess(request) else NexusQuote(quote(request), emptyList())
