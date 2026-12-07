package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue

/** An estimated quote waiting to be checked against the provider once it is reachable again. */
public data class ReconcileTask(
    /** The provider that should have answered. */
    public val providerId: ProviderId,
    /** The request that was estimated. */
    public val request: TaxRequest,
    /** The estimate that was returned instead. */
    public val estimate: TaxQuote,
    /** Why the provider could not answer, safe to log. */
    public val reason: String,
    /** When the estimate was made. */
    public val enqueuedAt: Instant,
    /** How many reconciliation attempts have already failed because the provider was still unavailable. */
    public val attempts: Int = 0,
) {
    init {
        require(estimate.estimated) { "Only estimated quotes need reconciling" }
        require(attempts >= 0) { "attempts must not be negative, but was $attempts" }
    }
}

/**
 * Estimated quotes waiting for reconciliation, oldest first.
 *
 * A full queue refuses new tasks rather than blocking a checkout. That loses no tax record: the estimate is still
 * stored, flagged as estimated, with its transaction, and a later reconciliation report can find it there.
 */
public interface ReconcileQueue {
    /** Adds [task]; returns false, and drops it, if the queue is full. */
    public fun offer(task: ReconcileTask): Boolean

    /** Removes and returns up to [max] tasks, oldest first. */
    public fun poll(max: Int): List<ReconcileTask>

    /** Tasks currently waiting. */
    public val size: Int
}

/**
 * A bounded, in-process [ReconcileQueue]. Tasks do not survive a restart; see [ReconcileQueue] for why that loses
 * no record of the estimate.
 */
public class InMemoryReconcileQueue(
    capacity: Int = DEFAULT_CAPACITY,
) : ReconcileQueue {
    private val tasks = ArrayBlockingQueue<ReconcileTask>(capacity)

    override fun offer(task: ReconcileTask): Boolean = tasks.offer(task)

    override fun poll(max: Int): List<ReconcileTask> {
        require(max >= 1) { "max must be at least 1, but was $max" }
        val drained = ArrayList<ReconcileTask>(minOf(max, tasks.size))
        tasks.drainTo(drained, max)
        return drained
    }

    override val size: Int get() = tasks.size

    private companion object {
        const val DEFAULT_CAPACITY = 10_000
    }
}
