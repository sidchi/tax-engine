package io.github.sidchi.tax.service.nexus

import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.nexus.SalesEntry
import io.github.sidchi.tax.nexus.ThresholdCrossing
import io.github.sidchi.tax.nexus.ThresholdTracker
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionalEventListener

/**
 * Feeds the sales ledger inside the database transaction that commits, voids or refunds a sale, so the ledger can
 * neither miss a committed sale nor count a rolled-back one.
 *
 * Two commits into one jurisdiction could each see the total without the other and both miss the crossing. An
 * advisory lock per jurisdiction with a threshold, held until the transaction ends, makes them take turns. Entries
 * list the country before the state, so the locks are always taken in the same order and cannot deadlock.
 */
@Component
class NexusRecorder(
    private val tracker: ThresholdTracker,
    private val crossings: ThresholdCrossingLog,
    private val jdbc: JdbcClient,
    private val events: ApplicationEventPublisher,
) {
    /** Records [entries] for the transaction [id], and any threshold they cross. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(id: TransactionId, entries: List<SalesEntry>) {
        entries.forEach { entry ->
            if (tracker.rulesFor(entry.jurisdiction) != null) lock(entry.jurisdiction)
            tracker.record(entry)?.let {
                crossings.append(id, it)
                events.publishEvent(it)
            }
        }
    }

    private fun lock(jurisdiction: Jurisdiction) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:key))")
            .param("key", "nexus:${jurisdiction.level}:${jurisdiction.code}")
            .query { _, _ -> true }
            .single()
    }
}

/** Tells operators about a crossing, once it is certain: after the commit that caused it. */
@Component
class ThresholdCrossingAlert(
    private val meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(ThresholdCrossingAlert::class.java)

    /** Logs a warning and counts the crossing. */
    @TransactionalEventListener
    fun onCrossing(crossing: ThresholdCrossing) {
        val jurisdiction = crossing.rule.jurisdiction
        log.warn(
            "Economic nexus threshold crossed in {} as of {}: {} in sales, {} transactions. Check registration.",
            jurisdiction.code,
            crossing.asOf,
            crossing.activity.sales,
            crossing.activity.transactionCount,
        )
        meters.counter("tax.nexus.threshold.crossings", "jurisdiction", jurisdiction.code).increment()
    }
}
