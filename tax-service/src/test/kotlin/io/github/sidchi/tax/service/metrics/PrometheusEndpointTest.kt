package io.github.sidchi.tax.service.metrics

import io.github.sidchi.tax.service.Fixtures
import io.github.sidchi.tax.service.Fixtures.uniqueKey
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.boot.test.web.client.getForEntity
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus

/** Scrapes the real endpoint after a real quote, so the wiring and the exported names are both covered. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false)
@Import(TestcontainersConfiguration::class)
class PrometheusEndpointTest(
    @Autowired private val rest: TestRestTemplate,
    @Autowired private val transactions: TransactionService,
) {
    @Test
    fun `provider calls, circuit state and queue depth are exported`() {
        transactions.quote(uniqueKey("metrics"), Fixtures.waRequest())

        val response = rest.getForEntity<String>("/actuator/prometheus")

        response.statusCode shouldBe HttpStatus.OK
        val body = response.body.orEmpty()
        body shouldContain """tax_provider_calls_seconds_count{outcome="success",provider="rule-table"}"""
        body shouldContain """tax_provider_circuit_state{provider="rule-table",state="closed"} 1.0"""
        body shouldContain "tax_reconcile_queue_size 0.0"
    }
}
