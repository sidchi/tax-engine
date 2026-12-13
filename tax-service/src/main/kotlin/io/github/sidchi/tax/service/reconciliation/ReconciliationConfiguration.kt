package io.github.sidchi.tax.service.reconciliation

import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.reconciliation.AlertPolicy
import io.github.sidchi.tax.reconciliation.AlertSeverity
import io.github.sidchi.tax.reconciliation.AlertSink
import io.github.sidchi.tax.reconciliation.ProviderLedger
import io.github.sidchi.tax.reconciliation.ReconciliationAlert
import io.github.sidchi.tax.reconciliation.ReconciliationReport
import io.github.sidchi.tax.reconciliation.Tolerance
import io.github.sidchi.tax.service.config.TaxEngineConfiguration
import io.github.sidchi.tax.service.lifecycle.TaxTransactionRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.LocalDate

/**
 * `tax-engine.reconciliation.*`. Reconciliation is off unless `enabled` is true, because it needs a
 * [ProviderLedger] bean (the provider's records) that the application has to supply.
 */
@ConfigurationProperties("tax-engine.reconciliation")
data class ReconciliationProperties(
    /** Whether to reconcile every day. */
    val enabled: Boolean = false,
    /** Cron expression (UTC) for the daily run, which reconciles the previous day. */
    val cron: String = DEFAULT_CRON,
    /** Per-transaction difference, in minor units of its currency, that still counts as a match. */
    val toleranceMinorUnits: Int = 0,
    /** Amount differences above this many minor units are critical; smaller ones are warnings. */
    val criticalMinorUnits: Int = AlertPolicy.DEFAULT_CRITICAL_MINOR_UNITS,
) {
    /** The comparison and alerting rules these properties describe. */
    fun settings(): ReconciliationSettings =
        ReconciliationSettings(Tolerance(toleranceMinorUnits), AlertPolicy(criticalMinorUnits))

    /** Defaults. */
    companion object {
        /** 02:30 UTC: after the day has closed everywhere that matters, before people start the next one. */
        const val DEFAULT_CRON = "0 30 2 * * *"
    }
}

/**
 * Wires daily reconciliation when `tax-engine.reconciliation.enabled=true`. The application must provide a
 * [ProviderLedger]; startup fails clearly if it does not, rather than reconciling against an empty ledger and
 * reporting every transaction as missing.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReconciliationProperties::class)
@ConditionalOnProperty(prefix = "tax-engine.reconciliation", name = ["enabled"], havingValue = "true")
class ReconciliationConfiguration {
    /** Alerts go to the application log unless the application supplies its own [AlertSink] (chat, pager). */
    @Bean
    @ConditionalOnMissingBean(AlertSink::class)
    fun alertSink(): AlertSink = LoggingAlertSink()

    /** The service that runs one reconciliation. */
    @Bean
    @Suppress("LongParameterList") // one parameter per collaborator, injected by Spring
    fun reconciliationService(
        transactions: TaxTransactionRepository,
        ledger: ProviderLedger,
        reports: JdbcReconciliationRepository,
        alerts: AlertSink,
        properties: ReconciliationProperties,
        clock: Clock,
    ) = ReconciliationService(transactions, ledger, reports, alerts, properties.settings(), clock)

    /** The daily schedule, for the provider that computes tax. */
    @Bean
    fun reconciliationJob(
        service: ReconciliationService,
        @Qualifier(TaxEngineConfiguration.UPSTREAM) upstream: TaxProvider,
        alerts: AlertSink,
        clock: Clock,
    ) = ReconciliationJob(service, upstream, alerts, clock)
}

/**
 * Reconciles yesterday's tax for one provider every day.
 *
 * A run that cannot complete (the provider's records are unreachable, the database is down) is itself reported as a
 * critical alert: silence from a reconciliation job must never be mistaken for "everything matched".
 */
class ReconciliationJob(
    private val service: ReconciliationService,
    private val provider: TaxProvider,
    private val alerts: AlertSink,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(ReconciliationJob::class.java)

    /** The scheduled entry point: reconciles the previous UTC day. */
    @Scheduled(cron = "\${tax-engine.reconciliation.cron:${ReconciliationProperties.DEFAULT_CRON}}", zone = "UTC")
    fun runDaily() {
        runFor(LocalDate.now(clock).minusDays(1))
    }

    /** Reconciles [taxDate] now; returns the report, or null if the run failed (and an alert was raised). */
    @Suppress("TooGenericExceptionCaught") // a failed run must be reported, whatever went wrong
    fun runFor(taxDate: LocalDate): ReconciliationReport? = try {
        service.reconcile(provider.id, taxDate)
    } catch (failure: RuntimeException) {
        log.error("Reconciliation of {} for {} failed", provider.id, taxDate, failure)
        alerts.send(
            ReconciliationAlert(
                severity = AlertSeverity.CRITICAL,
                providerId = provider.id,
                taxDate = taxDate,
                summary = "Reconciliation of ${provider.id} for $taxDate could not run: " +
                    failure.javaClass.simpleName,
                mismatches = emptyList(),
            ),
        )
        null
    }
}

/** Writes alerts to the application log: ERROR for critical ones, WARN otherwise, ids and amounts only. */
class LoggingAlertSink : AlertSink {
    private val log = LoggerFactory.getLogger(LoggingAlertSink::class.java)

    override fun send(alert: ReconciliationAlert) {
        val shown = alert.mismatches.take(MAX_LOGGED_MISMATCHES)
        val details = shown.joinToString("; ") {
            "${it.transactionId} ${it.kind} engine=${it.committedTax ?: "-"} provider=${it.providerTax ?: "-"}" +
                (if (it.estimated) " (estimate)" else "")
        }
        val more = alert.mismatches.size - shown.size
        val message = "{}: {}{}{}"
        val tail = if (more > 0) " ... and $more more" else ""
        if (alert.severity == AlertSeverity.CRITICAL) {
            log.error(message, alert.severity, alert.summary, if (details.isEmpty()) "" else " [$details]", tail)
        } else {
            log.warn(message, alert.severity, alert.summary, if (details.isEmpty()) "" else " [$details]", tail)
        }
    }

    private companion object {
        const val MAX_LOGGED_MISMATCHES = 20
    }
}
