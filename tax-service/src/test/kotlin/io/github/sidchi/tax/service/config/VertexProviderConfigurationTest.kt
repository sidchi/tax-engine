package io.github.sidchi.tax.service.config

import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.vertex.VertexTaxProvider
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Clock

/** Provider selection, without a database or a web server. */
class VertexProviderConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withUserConfiguration(VertexProviderConfiguration::class.java)
        .withBean(Clock::class.java, { Clock.systemUTC() })
        .withPropertyValues(
            "tax-engine.vertex.base-url=http://localhost:9999",
            "tax-engine.vertex.company-code=SAMPLE-CO",
            "tax-engine.vertex.product-classes.SAAS=SAMPLE-SAAS",
        )

    @Test
    fun `the adapter is not created unless it is selected`() {
        runner.run { context -> context.getBeansOfType(TaxProvider::class.java).size shouldBe 0 }
    }

    @Test
    fun `selecting vertex makes the adapter the upstream provider`() {
        runner
            .withPropertyValues(
                "tax-engine.provider=vertex",
                "VERTEX_CLIENT_ID=stub-client",
                "VERTEX_CLIENT_SECRET=not-a-secret",
            )
            .run { context ->
                context.getBean(TaxEngineConfiguration.UPSTREAM).shouldBeInstanceOf<VertexTaxProvider>()
            }
    }

    @Test
    fun `startup fails, naming the variable, when the secret is missing`() {
        runner
            .withPropertyValues("tax-engine.provider=vertex", "VERTEX_CLIENT_ID=stub-client")
            .run { context ->
                val failure = context.startupFailure.shouldNotBeNull()
                generateSequence(failure as Throwable) { it.cause }.last().message.orEmpty() shouldContain
                    "VERTEX_CLIENT_SECRET"
            }
    }
}
