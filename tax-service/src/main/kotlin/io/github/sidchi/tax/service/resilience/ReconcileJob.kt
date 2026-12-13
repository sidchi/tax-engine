package io.github.sidchi.tax.service.resilience

import io.github.sidchi.tax.resilience.ReconcileOutcome
import io.github.sidchi.tax.resilience.Reconciler
import io.github.sidchi.tax.service.config.ResilienceProperties
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.SchedulingConfigurer
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskRegistrar
import org.springframework.stereotype.Component

/**
 * Periodically re-quotes estimated quotes against the provider and logs what it found.
 *
 * Logs name the provider, the reason and the tax amounts, never the request: it holds the customer's address. Drift
 * and abandoned estimates are logged at WARN and ERROR so they reach alerting. Comparing committed tax with the
 * provider's own records is a separate job: the daily reconciliation in the `reconciliation` package.
 */
@Component
class ReconcileJob(
    private val reconciler: Reconciler,
    private val properties: ResilienceProperties,
) {
    private val log = LoggerFactory.getLogger(ReconcileJob::class.java)

    /** Reconciles one batch of queued estimates and returns the outcomes. */
    fun runOnce(): List<ReconcileOutcome> =
        reconciler.runOnce(properties.fallback.reconcileBatchSize).onEach(::report)

    private fun report(outcome: ReconcileOutcome) {
        val task = outcome.task
        when (outcome) {
            is ReconcileOutcome.Confirmed ->
                log.debug("Estimate from {} for provider {} confirmed", task.enqueuedAt, task.providerId)
            is ReconcileOutcome.Drifted ->
                log.warn(
                    "Estimate from {} for provider {} drifted: estimated tax {}, provider tax {}, difference {}",
                    task.enqueuedAt,
                    task.providerId,
                    task.estimate.totalTax,
                    outcome.actual.totalTax,
                    outcome.difference,
                )
            is ReconcileOutcome.Deferred ->
                log.info("Provider {} still unavailable ({}); estimate requeued", task.providerId, outcome.reason)
            is ReconcileOutcome.Abandoned ->
                log.error(
                    "Estimate from {} for provider {} abandoned and needs review: {}",
                    task.enqueuedAt,
                    task.providerId,
                    outcome.reason,
                )
        }
    }
}

/** Schedules [ReconcileJob] every `tax-engine.resilience.fallback.reconcile-interval` while the fallback is enabled. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class ReconcileScheduling(
    private val job: ReconcileJob,
    private val properties: ResilienceProperties,
) : SchedulingConfigurer {
    override fun configureTasks(registrar: ScheduledTaskRegistrar) {
        val fallback = properties.fallback
        if (fallback.enabled) {
            val interval = fallback.reconcileInterval
            registrar.addFixedDelayTask(FixedDelayTask({ job.runOnce() }, interval, interval))
        }
    }
}
