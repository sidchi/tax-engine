package io.github.sidchi.tax.service.config

import io.github.sidchi.tax.resilience.CircuitBreakerConfig
import io.github.sidchi.tax.resilience.ResiliencePolicy
import io.github.sidchi.tax.resilience.RetryPolicy
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * `tax-engine.resilience.*`: how the engine protects itself and its callers from a slow or failing tax provider.
 *
 * The retry and circuit-breaker settings bind straight onto tax-core's own types, so their defaults and validation
 * live in one place; an invalid value fails startup with the domain's message. Durations use Spring's format
 * (`500ms`, `2s`, `7d`).
 */
@ConfigurationProperties("tax-engine.resilience")
data class ResilienceProperties(
    /** Longest a single provider call may take before it is abandoned. */
    val timeout: Duration = ResiliencePolicy().timeout,
    /** Retries of unavailable providers. */
    val retry: RetryPolicy = RetryPolicy(),
    /** The per-provider circuit breaker. */
    val circuitBreaker: CircuitBreakerConfig = CircuitBreakerConfig(),
    /** The cached-rate fallback and the reconciliation of its estimates. */
    val fallback: Fallback = Fallback(),
) {
    /** The timeout and retry settings as tax-core's policy. */
    fun policy(): ResiliencePolicy = ResiliencePolicy(timeout, retry)

    /** `tax-engine.resilience.fallback.*`. */
    data class Fallback(
        /** Whether to estimate from cached rates while the provider is unavailable, rather than fail the request. */
        val enabled: Boolean = true,
        /** Oldest cached snapshot an estimate may use. */
        val maxAge: Duration = Duration.ofDays(DEFAULT_MAX_AGE_DAYS),
        /** Address-and-product keys kept in the rate cache. */
        val cacheSize: Int = DEFAULT_CAPACITY,
        /** Estimates that can wait for reconciliation at once. */
        val queueCapacity: Int = DEFAULT_CAPACITY,
        /** How often queued estimates are re-quoted against the provider. */
        val reconcileInterval: Duration = Duration.ofMinutes(1),
        /** Estimates reconciled per run. */
        val reconcileBatchSize: Int = DEFAULT_BATCH_SIZE,
        /** Re-quotes that may find the provider still unavailable before an estimate is given up on. */
        val reconcileMaxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    ) {
        private companion object {
            const val DEFAULT_MAX_AGE_DAYS = 7L
            const val DEFAULT_CAPACITY = 10_000
            const val DEFAULT_BATCH_SIZE = 100
            const val DEFAULT_MAX_ATTEMPTS = 10
        }
    }
}
