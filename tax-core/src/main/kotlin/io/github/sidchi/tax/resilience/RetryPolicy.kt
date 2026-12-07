package io.github.sidchi.tax.resilience

import java.time.Duration
import java.util.random.RandomGenerator
import kotlin.math.pow

/**
 * How often, and how patiently, a failed provider call is retried.
 *
 * Only failures that say nothing about the request itself are retried (see [ResilientTaxProvider]); a rejected
 * request fails the same way every time. Retries are bounded twice: by [maxAttempts], and by [maxElapsed], the time
 * budget of the whole call including backoff. The budget is what a checkout actually cares about: three attempts
 * that each time out after two seconds are worse than one attempt and a fast fallback.
 *
 * Backoff is exponential with **full jitter**: before retry `n` the caller sleeps a uniformly random duration between
 * zero and `min(maxBackoff, initialBackoff × multiplier^(n-1))`. The randomness spreads out retries from many
 * checkouts that failed at the same moment, so a provider recovering from an outage is not hit by synchronized waves.
 */
public data class RetryPolicy(
    /** Attempts in total, including the first; 1 disables retries. */
    public val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /** Backoff ceiling before the first retry. */
    public val initialBackoff: Duration = Duration.ofMillis(DEFAULT_INITIAL_BACKOFF_MILLIS),
    /** Largest backoff ceiling, however many retries came before. */
    public val maxBackoff: Duration = Duration.ofMillis(DEFAULT_MAX_BACKOFF_MILLIS),
    /** Growth factor of the backoff ceiling per retry. */
    public val multiplier: Double = DEFAULT_MULTIPLIER,
    /** Time budget for the whole call: a retry is only started if it can finish within it. */
    public val maxElapsed: Duration = Duration.ofMillis(DEFAULT_MAX_ELAPSED_MILLIS),
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, but was $maxAttempts" }
        require(!initialBackoff.isNegative) { "initialBackoff must not be negative, but was $initialBackoff" }
        require(maxBackoff >= initialBackoff) { "maxBackoff ($maxBackoff) must be at least initialBackoff" }
        require(multiplier >= 1.0) { "multiplier must be at least 1, but was $multiplier" }
        require(maxElapsed.isPositive) { "maxElapsed must be positive, but was $maxElapsed" }
    }

    /** The largest backoff before retry number [retry] (1 for the first retry): the jitter's upper bound. */
    public fun backoffCeiling(retry: Int): Duration {
        require(retry >= 1) { "Retries are numbered from 1, but got $retry" }
        val nanos = initialBackoff.toNanos() * multiplier.pow(retry - 1)
        return if (nanos >= maxBackoff.toNanos()) maxBackoff else Duration.ofNanos(nanos.toLong())
    }

    /** A random backoff before retry number [retry], uniform between zero and [backoffCeiling] inclusive. */
    public fun backoff(retry: Int, random: RandomGenerator): Duration {
        val ceiling = backoffCeiling(retry).toNanos()
        return if (ceiling == 0L) Duration.ZERO else Duration.ofNanos(random.nextLong(ceiling + 1))
    }

    /** Defaults sized for a synchronous checkout call. */
    public companion object {
        private const val DEFAULT_MAX_ATTEMPTS = 3
        private const val DEFAULT_INITIAL_BACKOFF_MILLIS = 100L
        private const val DEFAULT_MAX_BACKOFF_MILLIS = 1_000L
        private const val DEFAULT_MULTIPLIER = 2.0
        private const val DEFAULT_MAX_ELAPSED_MILLIS = 5_000L

        /** A single attempt and no retries. */
        public val NONE: RetryPolicy = RetryPolicy(maxAttempts = 1)
    }
}
