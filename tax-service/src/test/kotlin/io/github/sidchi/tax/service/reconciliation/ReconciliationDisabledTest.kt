package io.github.sidchi.tax.service.reconciliation

import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import

/** Reconciliation needs a provider ledger the application supplies, so by default nothing of it is wired. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class ReconciliationDisabledTest(
    @Autowired private val context: ApplicationContext,
) {
    @Test
    fun `reconciliation is off unless enabled`() {
        context.getBeansOfType(ReconciliationService::class.java).shouldBeEmpty()
        context.getBeansOfType(ReconciliationJob::class.java).shouldBeEmpty()
    }
}
