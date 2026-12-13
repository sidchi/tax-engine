package io.github.sidchi.tax.service.reconciliation

import io.github.sidchi.tax.reconciliation.AlertSink
import io.github.sidchi.tax.reconciliation.InMemoryProviderLedger
import io.github.sidchi.tax.reconciliation.ProviderLedger
import io.github.sidchi.tax.reconciliation.Tolerance
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import java.time.LocalDate

/** With reconciliation switched on, the service, job and alert sink are wired from the properties. */
@SpringBootTest(
    properties = [
        "tax-engine.reconciliation.enabled=true",
        "tax-engine.reconciliation.tolerance-minor-units=2",
        "tax-engine.reconciliation.critical-minor-units=500",
    ],
)
@Import(TestcontainersConfiguration::class, ReconciliationEnabledTest.LedgerConfiguration::class)
class ReconciliationEnabledTest(
    @Autowired private val service: ReconciliationService,
    @Autowired private val job: ReconciliationJob,
    @Autowired private val properties: ReconciliationProperties,
    @Autowired private val sink: AlertSink,
) {
    /** The application's side of the contract: where the provider's records come from. */
    @TestConfiguration(proxyBeanMethods = false)
    class LedgerConfiguration {
        @Bean
        fun providerLedger(): ProviderLedger = InMemoryProviderLedger()
    }

    @Test
    fun `enabling it wires the service, the job and a logging alert sink from the properties`() {
        properties.toleranceMinorUnits shouldBe 2
        properties.criticalMinorUnits shouldBe 500
        properties.cron shouldBe ReconciliationProperties.DEFAULT_CRON
        properties.settings().tolerance shouldBe Tolerance(2)
        properties.settings().alertPolicy.criticalMinorUnits shouldBe 500
        sink.shouldBeInstanceOf<LoggingAlertSink>()
    }

    @Test
    fun `a day with nothing on either side reconciles cleanly`() {
        val report = job.runFor(LocalDate.of(2031, 3, 1)).shouldNotBeNull()

        report.isClean shouldBe true
        service.latest(report.providerId, report.taxDate) shouldBe report
    }
}
