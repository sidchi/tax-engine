package io.github.sidchi.tax.service.metrics

import io.github.sidchi.tax.resilience.CircuitState
import io.github.sidchi.tax.resilience.ReconcileQueue
import io.github.sidchi.tax.resilience.ResilientTaxProvider
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.binder.MeterBinder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Gauges for the state an on-call engineer asks about first: is the circuit open, and are estimates piling up? */
@Configuration(proxyBeanMethods = false)
class MetricsConfiguration {
    /**
     * `tax.provider.circuit.state` has one series per state, 1 for the current state and 0 for the others, which is
     * easier to alert on than an enum ordinal. `tax.reconcile.queue.size` is the number of unconfirmed estimates
     * waiting for the provider.
     */
    @Bean
    fun resilienceMetrics(provider: ResilientTaxProvider, queue: ReconcileQueue): MeterBinder =
        MeterBinder { registry ->
            CircuitState.entries.forEach { state ->
                Gauge.builder("tax.provider.circuit.state", provider.breaker) { breaker ->
                    if (breaker.state == state) 1.0 else 0.0
                }
                    .tag("provider", provider.breaker.providerId.value)
                    .tag("state", state.name.lowercase())
                    .register(registry)
            }
            Gauge.builder("tax.reconcile.queue.size", queue) { it.size.toDouble() }.register(registry)
        }
}
