package io.github.sidchi.tax.service.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import java.time.Duration

/** `tax-engine.resilience.*` binds onto tax-core's own policy types, defaults included. No Spring context needed. */
class ResiliencePropertiesTest {
    private fun bind(vararg properties: Pair<String, String>): ResilienceProperties =
        Binder(MapConfigurationPropertySource(properties.toMap()))
            .bind("tax-engine.resilience", ResilienceProperties::class.java)
            .orElseGet { ResilienceProperties() }

    @Test
    fun `binds nested settings onto the core types and keeps defaults for the rest`() {
        val properties = bind(
            "tax-engine.resilience.timeout" to "750ms",
            "tax-engine.resilience.retry.max-attempts" to "5",
            "tax-engine.resilience.retry.max-elapsed" to "3s",
            "tax-engine.resilience.circuit-breaker.open-duration" to "10s",
            "tax-engine.resilience.circuit-breaker.failure-rate-threshold" to "0.25",
            "tax-engine.resilience.fallback.enabled" to "false",
            "tax-engine.resilience.fallback.max-age" to "2d",
        )

        properties.policy().timeout shouldBe Duration.ofMillis(750)
        properties.retry.maxAttempts shouldBe 5
        properties.retry.maxElapsed shouldBe Duration.ofSeconds(3)
        properties.retry.initialBackoff shouldBe Duration.ofMillis(100)
        properties.circuitBreaker.openDuration shouldBe Duration.ofSeconds(10)
        properties.circuitBreaker.failureRateThreshold shouldBe 0.25
        properties.circuitBreaker.slidingWindowSize shouldBe 20
        properties.fallback.enabled shouldBe false
        properties.fallback.maxAge shouldBe Duration.ofDays(2)
        properties.fallback.queueCapacity shouldBe 10_000
    }

    @Test
    fun `nothing configured means the documented defaults`() {
        bind() shouldBe ResilienceProperties()
        ResilienceProperties().policy().timeout shouldBe Duration.ofSeconds(2)
    }

    @Test
    fun `an invalid setting fails binding with the domain's own message`() {
        val error = shouldThrow<BindException> { bind("tax-engine.resilience.retry.max-attempts" to "0") }

        // Spring wraps the constructor's exception (in a BeanInstantiationException); the root cause is the domain's.
        val rootCause = generateSequence<Throwable>(error) { it.cause }.last()
        rootCause.shouldBeInstanceOf<IllegalArgumentException>()
        rootCause.message.orEmpty() shouldContain "maxAttempts must be at least 1"
    }
}
