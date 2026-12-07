package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.JurisdictionRate
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.YearMonth

/**
 * A [TaxProvider] decorator that keeps checkout working while [primary] is unavailable.
 *
 * Every successful answer from [primary] is remembered in [cache]: for each line, the levies applied to that product
 * at that address. When [primary] throws [TaxProviderException.Unavailable] (down, timing out, or its circuit is
 * open), the request is recalculated with [QuoteCalculator] from the cached levies, returned with
 * [TaxQuote.estimated] set, and queued on [queue] so it can be checked against the provider later.
 *
 * It fails closed. The original failure is rethrown, and nothing is estimated, unless **every** line has a usable
 * snapshot, meaning one that is:
 * - at most [maxAge] old, so corrections to the provider's data reach the cache, and
 * - for a tax point in the same calendar month as the request. Rate changes take effect at the start of a month
 *   (usually a quarter) almost everywhere, so a snapshot from another month may predate one.
 *
 * Only unavailability falls back. A rejected request or an address the provider does not cover would get the same
 * answer from cached data, and a provider returning bad data keeps failing loudly until its circuit breaker opens,
 * at which point the failures become [TaxProviderException.Unavailable] and do fall back.
 *
 * Learning is careful too: estimated quotes are never cached (no feedback loop), and neither are zero-amount lines,
 * because a provider may report no jurisdictions for a free line even when the product is taxable there.
 */
public class CachedRateFallbackProvider(
    private val primary: TaxProvider,
    private val cache: RateCache,
    private val queue: ReconcileQueue,
    private val clock: Clock,
    private val maxAge: Duration = Duration.ofDays(DEFAULT_MAX_AGE_DAYS),
) : TaxProvider {
    init {
        require(maxAge.isPositive) { "maxAge must be positive, but was $maxAge" }
    }

    override val id: ProviderId get() = primary.id

    override fun quote(request: TaxRequest): TaxQuote {
        val quote = try {
            primary.quote(request)
        } catch (unavailable: TaxProviderException.Unavailable) {
            return estimate(request, unavailable)
        }
        remember(request, quote)
        return quote
    }

    private fun remember(request: TaxRequest, quote: TaxQuote) {
        if (quote.estimated) {
            return
        }
        val observedAt = clock.instant()
        request.lines
            .mapNotNull { line -> quote.line(line.id)?.let { line to it } }
            .filterNot { (_, result) -> result.taxableAmount.isZero }
            .forEach { (line, result) ->
                val snapshot = RateSnapshot(
                    levies = result.jurisdictions.map { it.levy },
                    providerId = primary.id,
                    transactionDate = request.transactionDate,
                    observedAt = observedAt,
                )
                cache.put(RateKey.of(request.taxAddress, line.taxCode), snapshot)
            }
    }

    private fun estimate(request: TaxRequest, cause: TaxProviderException.Unavailable): TaxQuote {
        val now = clock.instant()
        val rates: Map<LineId, List<JurisdictionRate>> = request.lines.associate { line ->
            line.id to (usableLevies(RateKey.of(request.taxAddress, line.taxCode), request, now) ?: throw cause)
        }
        val estimate = QuoteCalculator.calculate(request, rates).copy(estimated = true)
        // A full queue is not a reason to fail the checkout: the stored transaction still says "estimated".
        queue.offer(ReconcileTask(primary.id, request, estimate, cause.reason, now))
        return estimate
    }

    private fun usableLevies(key: RateKey, request: TaxRequest, now: Instant): List<JurisdictionRate>? {
        val snapshot = cache.get(key) ?: return null
        val fresh = Duration.between(snapshot.observedAt, now) <= maxAge
        val sameMonth = YearMonth.from(snapshot.transactionDate) == YearMonth.from(request.transactionDate)
        return snapshot.levies.takeIf { fresh && sameMonth }
    }

    private companion object {
        const val DEFAULT_MAX_AGE_DAYS = 7L
    }
}
