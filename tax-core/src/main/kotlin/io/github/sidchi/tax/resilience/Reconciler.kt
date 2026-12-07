package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException

/** What reconciling one [ReconcileTask] found. */
public sealed interface ReconcileOutcome {
    /** The task this outcome is for. */
    public val task: ReconcileTask

    /** The provider now gives the same tax per jurisdiction and rate as the estimate did. */
    public data class Confirmed(override val task: ReconcileTask) : ReconcileOutcome

    /**
     * The provider now gives different tax than the estimate: a rate changed, or the address sources to different
     * jurisdictions. [difference] is positive when the estimate undercharged.
     */
    public data class Drifted(
        override val task: ReconcileTask,
        /** The provider's answer. */
        public val actual: TaxQuote,
    ) : ReconcileOutcome {
        /** Provider tax minus estimated tax. */
        public val difference: Money get() = actual.totalTax - task.estimate.totalTax
    }

    /** The provider is still unavailable; the task was put back on the queue. */
    public data class Deferred(
        override val task: ReconcileTask,
        /** Why the provider could not answer. */
        public val reason: String,
    ) : ReconcileOutcome

    /** The task was dropped and needs a person: the provider refused it, or it ran out of attempts or queue room. */
    public data class Abandoned(
        override val task: ReconcileTask,
        /** Why it was given up. */
        public val reason: String,
    ) : ReconcileOutcome
}

/**
 * Checks estimated quotes against the provider once it is reachable again.
 *
 * [provider] must be the provider *without* the cached-rate fallback (typically the [ResilientTaxProvider]), or an
 * estimate could be "confirmed" by another estimate. An estimated answer is therefore treated like an unavailable
 * provider.
 *
 * Reconciliation only finds and reports differences. Correcting tax already charged is a business decision (absorb a
 * small undercharge, issue an adjustment) that belongs with the audit and reconciliation reports, not here.
 */
public class Reconciler(
    private val provider: TaxProvider,
    private val queue: ReconcileQueue,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, but was $maxAttempts" }
    }

    /** Reconciles up to [batchSize] queued tasks, oldest first, and returns what each one found. */
    public fun runOnce(batchSize: Int = DEFAULT_BATCH_SIZE): List<ReconcileOutcome> =
        queue.poll(batchSize).map(::reconcile)

    private fun reconcile(task: ReconcileTask): ReconcileOutcome = try {
        compare(task, provider.quote(task.request))
    } catch (unavailable: TaxProviderException.Unavailable) {
        defer(task, unavailable.reason)
    } catch (refused: TaxProviderException) {
        ReconcileOutcome.Abandoned(task, refused.message ?: refused.javaClass.simpleName)
    }

    private fun compare(task: ReconcileTask, actual: TaxQuote): ReconcileOutcome = when {
        actual.estimated -> defer(task, "provider answered with an estimate")
        actual.jurisdictions.toSet() == task.estimate.jurisdictions.toSet() -> ReconcileOutcome.Confirmed(task)
        else -> ReconcileOutcome.Drifted(task, actual)
    }

    private fun defer(task: ReconcileTask, reason: String): ReconcileOutcome {
        val retried = task.copy(attempts = task.attempts + 1)
        return when {
            retried.attempts >= maxAttempts ->
                ReconcileOutcome.Abandoned(retried, "provider still unavailable after $maxAttempts attempts: $reason")
            !queue.offer(retried) -> ReconcileOutcome.Abandoned(retried, "reconcile queue is full")
            else -> ReconcileOutcome.Deferred(retried, reason)
        }
    }

    private companion object {
        const val DEFAULT_MAX_ATTEMPTS = 10
        const val DEFAULT_BATCH_SIZE = 100
    }
}
