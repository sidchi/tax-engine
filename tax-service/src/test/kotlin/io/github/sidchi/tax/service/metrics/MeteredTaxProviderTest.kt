package io.github.sidchi.tax.service.metrics

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import io.github.sidchi.tax.service.Fixtures
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test

class MeteredTaxProviderTest {
    private val registry = SimpleMeterRegistry()

    private fun failing(failure: RuntimeException) = object : TaxProvider {
        override val id = ProviderId("stub")

        override fun quote(request: TaxRequest): TaxQuote = throw failure
    }

    private fun count(provider: String, outcome: String): Long =
        registry.get(MeteredTaxProvider.NAME).tags("provider", provider, "outcome", outcome).timer().count()

    @Test
    fun `a successful call is timed and its quote returned unchanged`() {
        val rules = RuleTableProvider(SampleRuleTable.TABLE)
        val request = Fixtures.waRequest()

        MeteredTaxProvider(rules, registry).quote(request) shouldBe rules.quote(request)

        count(rules.id.value, "success") shouldBe 1
    }

    @Test
    fun `provider failures are tagged by kind and rethrown as they are`() {
        val id = ProviderId("stub")
        val failures = mapOf(
            "unavailable" to TaxProviderException.Unavailable(id, "down"),
            "invalid_response" to TaxProviderException.InvalidResponse(id, "garbage"),
            "rejected" to TaxProviderException.Rejected(id, "bad address"),
        )

        failures.forEach { (outcome, failure) ->
            val thrown = shouldThrow<TaxProviderException> {
                MeteredTaxProvider(failing(failure), registry).quote(Fixtures.waRequest())
            }
            (thrown === failure) shouldBe true
            count("stub", outcome) shouldBe 1
        }
    }

    @Test
    fun `an unexpected exception is still timed, as an error`() {
        shouldThrow<IllegalStateException> {
            MeteredTaxProvider(failing(IllegalStateException("bug")), registry).quote(Fixtures.waRequest())
        }

        count("stub", "error") shouldBe 1
    }
}
