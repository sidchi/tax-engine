package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProviderException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.time.Duration
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ResilientTaxProviderSpec : FunSpec({
    val executor = Executors.newVirtualThreadPerTaskExecutor()
    afterSpec { executor.close() }

    val request = SampleData.request(listOf(line("seat", "100.00")))
    val policy = ResiliencePolicy(
        timeout = Duration.ofSeconds(1),
        retry = RetryPolicy(
            maxAttempts = 3,
            initialBackoff = Duration.ofMillis(100),
            maxBackoff = Duration.ofSeconds(1),
            maxElapsed = Duration.ofSeconds(10),
        ),
    )
    // Strict enough that two failures in a row open the circuit; most tests use the lenient one so it stays closed.
    val strict = CircuitBreakerConfig(slidingWindowSize = 2, minimumCalls = 2, failureRateThreshold = 1.0)
    val lenient = CircuitBreakerConfig(slidingWindowSize = 10, minimumCalls = 10)

    lateinit var clock: MutableClock
    lateinit var sleeper: RecordingSleeper
    lateinit var remote: ScriptedProvider

    beforeTest {
        clock = MutableClock()
        sleeper = RecordingSleeper(clock)
        remote = ScriptedProvider()
    }

    fun resilient(resiliencePolicy: ResiliencePolicy = policy, breaker: CircuitBreakerConfig = lenient) =
        ResilientTaxProvider(
            delegate = remote,
            policy = resiliencePolicy,
            breaker = CircuitBreaker(remote.id, breaker, clock),
            executor = executor,
            clock = clock,
            sleeper = sleeper,
            random = Random(42),
        )

    test("passes a healthy provider's answer through untouched, under the provider's own id") {
        remote.thenAnswer()
        val provider = resilient()

        provider.quote(request) shouldBe ScriptedProvider.rules.quote(request)
        provider.id shouldBe remote.id
        remote.calls shouldBe 1
        sleeper.sleeps.shouldBeEmpty()
    }

    test("retries an unavailable provider with jittered exponential backoff until it answers") {
        remote.thenFail(times = 2).thenAnswer()

        resilient().quote(request).totalTax shouldBe ScriptedProvider.rules.quote(request).totalTax

        remote.calls shouldBe 3
        sleeper.sleeps shouldHaveSize 2
        sleeper.sleeps[0] shouldBeLessThanOrEqualTo Duration.ofMillis(100)
        sleeper.sleeps[1] shouldBeLessThanOrEqualTo Duration.ofMillis(200)
    }

    test("gives up after maxAttempts and rethrows the last failure") {
        val last = remote.unavailable("HTTP 429")
        remote.thenFail(times = 2).thenFail { last }

        shouldThrow<TaxProviderException.Unavailable> { resilient().quote(request) } shouldBeSameInstanceAs last
        remote.calls shouldBe 3
    }

    test("does not retry a request the provider rejected, or an answer it could not trust") {
        val rejected = TaxProviderException.Rejected(remote.id, "unknown product class")
        val invalid = TaxProviderException.InvalidResponse(remote.id, "line 2 missing")
        remote.thenFail { rejected }.thenFail { invalid }
        val provider = resilient()

        shouldThrow<TaxProviderException.Rejected> { provider.quote(request) } shouldBeSameInstanceAs rejected
        shouldThrow<TaxProviderException.InvalidResponse> { provider.quote(request) } shouldBeSameInstanceAs invalid
        remote.calls shouldBe 2
        sleeper.sleeps.shouldBeEmpty()
    }

    test("a rejected request does not count against the provider's health, an untrustworthy answer does") {
        remote.thenFail(times = 2) { TaxProviderException.Rejected(remote.id, "bad address") }
        val provider = resilient(breaker = strict)
        repeat(2) { shouldThrow<TaxProviderException.Rejected> { provider.quote(request) } }
        provider.breaker.state shouldBe CircuitState.CLOSED

        remote.thenFail(times = 2) { TaxProviderException.InvalidResponse(remote.id, "tax does not add up") }
        repeat(2) { shouldThrow<TaxProviderException.InvalidResponse> { provider.quote(request) } }
        provider.breaker.state shouldBe CircuitState.OPEN
    }

    test("an open circuit fails fast, without calling the provider or waiting") {
        remote.thenFail(times = 2) { TaxProviderException.InvalidResponse(remote.id, "garbage") }
        val provider = resilient(breaker = strict)
        repeat(2) { shouldThrow<TaxProviderException.InvalidResponse> { provider.quote(request) } }

        val error = shouldThrow<TaxProviderException.Unavailable> { provider.quote(request) }

        error.reason shouldContain "circuit breaker is open"
        remote.calls shouldBe 2
        sleeper.sleeps.shouldBeEmpty()
    }

    test("stops retrying as soon as the retries open the circuit") {
        remote.thenFail(times = 2)

        val error = shouldThrow<TaxProviderException.Unavailable> { resilient(breaker = strict).quote(request) }

        error.reason shouldContain "circuit"
        remote.calls shouldBe 2 // the third attempt was refused by the breaker the first two opened
    }

    test("abandons an attempt that outlives its timeout and interrupts it") {
        val interrupted = CountDownLatch(1)
        remote.then {
            try {
                Thread.sleep(Duration.ofSeconds(30))
            } catch (expected: InterruptedException) {
                interrupted.countDown()
            }
            ScriptedProvider.rules.quote(it)
        }
        val impatient = policy.copy(timeout = Duration.ofMillis(100), retry = RetryPolicy.NONE)

        val error = shouldThrow<TaxProviderException.Unavailable> { resilient(impatient).quote(request) }

        error.reason shouldBe "no answer within 100 ms"
        interrupted.await(5, TimeUnit.SECONDS).shouldBeTrue()
    }

    test("does not start a retry that could not finish within the time budget") {
        val budget = policy.copy(retry = policy.retry.copy(maxAttempts = 5, maxElapsed = Duration.ofMillis(1500)))
        remote.then {
            clock.advance(Duration.ofMillis(600)) // a slow failure: 0.6 s gone, and a retry may take 1 s more
            throw remote.unavailable("HTTP 504")
        }

        shouldThrow<TaxProviderException.Unavailable> { resilient(budget).quote(request) }.reason shouldBe "HTTP 504"
        remote.calls shouldBe 1
    }

    test("the breaker must guard the provider it wraps") {
        shouldThrow<IllegalArgumentException> {
            ResilientTaxProvider(
                remote,
                policy,
                CircuitBreaker(ProviderId("other"), lenient, clock),
                executor,
            )
        }
    }

    test("rejects a non-positive timeout") {
        shouldThrow<IllegalArgumentException> { ResiliencePolicy(timeout = Duration.ZERO) }
    }
})
