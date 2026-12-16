package io.github.sidchi.tax.service.config

import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import io.github.sidchi.tax.resilience.CachedRateFallbackProvider
import io.github.sidchi.tax.resilience.CircuitBreaker
import io.github.sidchi.tax.resilience.CircuitState
import io.github.sidchi.tax.resilience.InMemoryRateCache
import io.github.sidchi.tax.resilience.InMemoryReconcileQueue
import io.github.sidchi.tax.resilience.RateCache
import io.github.sidchi.tax.resilience.ReconcileQueue
import io.github.sidchi.tax.resilience.Reconciler
import io.github.sidchi.tax.resilience.ResilientTaxProvider
import io.github.sidchi.tax.service.metrics.MeteredTaxProvider
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import java.time.Clock
import java.time.ZoneOffset
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Default wiring for the engine's collaborators; each bean steps aside when the application defines its own.
 *
 * Provider calls go through a stack of decorators, outermost first:
 *
 * ```
 * CachedRateFallbackProvider   estimates from cached rates while the provider is unavailable  (@Primary TaxProvider)
 *   ResilientTaxProvider       timeout, retries with backoff, circuit breaker                  (reconciles estimates)
 *     MeteredTaxProvider       times each attempt
 *       upstream TaxProvider   the provider that actually computes tax                          (@Qualifier UPSTREAM)
 * ```
 *
 * Code that needs "a tax provider" gets the whole stack. The [Reconciler] deliberately gets the stack *without* the
 * fallback, so an estimate is only ever confirmed by the real provider.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ResilienceProperties::class)
class TaxEngineConfiguration {
    private val log = LoggerFactory.getLogger(TaxEngineConfiguration::class.java)

    /**
     * The provider that computes tax: the in-house rule-table provider over the **sample** rule table (illustrative
     * rates, not tax advice). `tax-engine.provider=vertex` selects the Vertex-style adapter instead, and an
     * application can define its own bean with the [UPSTREAM] qualifier.
     */
    @Bean
    @Qualifier(UPSTREAM)
    @ConditionalOnMissingBean(name = [UPSTREAM])
    @ConditionalOnProperty("tax-engine.provider", havingValue = "rule-table", matchIfMissing = true)
    fun upstreamTaxProvider(): TaxProvider = RuleTableProvider(SampleRuleTable.TABLE)

    /**
     * Virtual threads for provider calls, so a call can be abandoned at its timeout. Wrapped rather than exposed as
     * an [ExecutorService] bean, which would displace Spring Boot's own application task executor.
     */
    @Bean(destroyMethod = "close")
    fun providerCallExecutor(): ProviderCallExecutor = ProviderCallExecutor(Executors.newVirtualThreadPerTaskExecutor())

    /** Timeout, retries and a circuit breaker around the upstream provider. */
    @Bean
    fun resilientTaxProvider(
        @Qualifier(UPSTREAM) upstream: TaxProvider,
        properties: ResilienceProperties,
        executor: ProviderCallExecutor,
        clock: Clock,
        meters: MeterRegistry,
    ): ResilientTaxProvider {
        val breaker = CircuitBreaker(upstream.id, properties.circuitBreaker, clock) { transition ->
            if (transition.to == CircuitState.OPEN) {
                log.warn("Circuit for tax provider {} opened; calls fail fast until it recovers", transition.providerId)
            } else {
                log.info("Circuit for tax provider {}: {} -> {}", transition.providerId, transition.from, transition.to)
            }
        }
        val metered = MeteredTaxProvider(upstream, meters)
        return ResilientTaxProvider(metered, properties.policy(), breaker, executor.executor, clock)
    }

    /** Rates learned from the provider's answers, for estimates during an outage. */
    @Bean
    @ConditionalOnMissingBean(RateCache::class)
    fun rateCache(properties: ResilienceProperties): RateCache = InMemoryRateCache(properties.fallback.cacheSize)

    /** Estimates waiting to be checked against the provider. */
    @Bean
    @ConditionalOnMissingBean(ReconcileQueue::class)
    fun reconcileQueue(properties: ResilienceProperties): ReconcileQueue =
        InMemoryReconcileQueue(properties.fallback.queueCapacity)

    /** The provider the rest of the service uses: the resilient provider, plus the cached-rate fallback if enabled. */
    @Bean
    @Primary
    fun taxProvider(
        resilient: ResilientTaxProvider,
        rateCache: RateCache,
        reconcileQueue: ReconcileQueue,
        properties: ResilienceProperties,
        clock: Clock,
    ): TaxProvider = if (properties.fallback.enabled) {
        CachedRateFallbackProvider(resilient, rateCache, reconcileQueue, clock, properties.fallback.maxAge)
    } else {
        resilient
    }

    /** Re-quotes estimates against the provider without the fallback; scheduled by [ReconcileJob]. */
    @Bean
    fun reconciler(resilient: ResilientTaxProvider, queue: ReconcileQueue, properties: ResilienceProperties) =
        Reconciler(resilient, queue, properties.fallback.reconcileMaxAttempts)

    /**
     * UTC, truncated to milliseconds: PostgreSQL stores microseconds, so a nanosecond clock would produce timestamps
     * that change when they are saved and read back.
     */
    @Bean
    @ConditionalOnMissingBean(Clock::class)
    fun clock(): Clock = Clock.tickMillis(ZoneOffset.UTC)

    /** Bean names and qualifiers. */
    companion object {
        /** Qualifier (and bean name) of the provider that computes tax, below the resilience decorators. */
        const val UPSTREAM = "upstreamTaxProvider"
    }
}

/** Owns the executor provider calls run on, and shuts it down with the application context. */
class ProviderCallExecutor(
    /** The executor itself. */
    val executor: ExecutorService,
) : AutoCloseable {
    override fun close() = executor.close()
}
