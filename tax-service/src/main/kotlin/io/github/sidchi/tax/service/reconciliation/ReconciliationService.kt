package io.github.sidchi.tax.service.reconciliation

import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.reconciliation.AlertPolicy
import io.github.sidchi.tax.reconciliation.AlertSink
import io.github.sidchi.tax.reconciliation.ProviderLedger
import io.github.sidchi.tax.reconciliation.Reconciliation
import io.github.sidchi.tax.reconciliation.ReconciliationReport
import io.github.sidchi.tax.reconciliation.Tolerance
import io.github.sidchi.tax.service.lifecycle.TaxTransactionRepository
import java.time.Clock
import java.time.LocalDate

/** How strictly reconciliation compares, and when a difference becomes an alert. */
data class ReconciliationSettings(
    /** Per-transaction difference that still counts as a match. */
    val tolerance: Tolerance = Tolerance(),
    /** Which differences are critical rather than warnings. */
    val alertPolicy: AlertPolicy = AlertPolicy(),
)

/**
 * Compares the tax the engine committed for a date with the provider's own records, keeps the report, and alerts a
 * person when they disagree.
 *
 * The comparison itself is [Reconciliation.compare], a pure function; this class only fetches its two inputs, stores
 * the result and routes the alert. The report is stored before the alert is sent, so an alert always has a report
 * to point at.
 */
class ReconciliationService(
    private val transactions: TaxTransactionRepository,
    private val ledger: ProviderLedger,
    private val reports: JdbcReconciliationRepository,
    private val alerts: AlertSink,
    private val settings: ReconciliationSettings,
    private val clock: Clock,
) {
    /**
     * Reconciles [providerId]'s transactions with tax point date [taxDate] and returns the stored report.
     *
     * @throws RuntimeException if the provider's records cannot be fetched; nothing is stored or alerted then.
     */
    fun reconcile(providerId: ProviderId, taxDate: LocalDate): ReconciliationReport {
        val report = Reconciliation.compare(
            providerId = providerId,
            taxDate = taxDate,
            transactions = transactions.findCommittedByTransactionDate(taxDate),
            records = ledger.records(providerId, taxDate),
            tolerance = settings.tolerance,
            generatedAt = clock.instant(),
        )
        reports.save(report)
        settings.alertPolicy.evaluate(report)?.let(alerts::send)
        return report
    }

    /** The latest stored report for [providerId] and [taxDate], if any. */
    fun latest(providerId: ProviderId, taxDate: LocalDate): ReconciliationReport? =
        reports.findLatest(providerId, taxDate)
}
