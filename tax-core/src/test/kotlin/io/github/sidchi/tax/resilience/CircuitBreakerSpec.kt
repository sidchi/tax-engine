package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.resilience.CircuitState.CLOSED
import io.github.sidchi.tax.resilience.CircuitState.HALF_OPEN
import io.github.sidchi.tax.resilience.CircuitState.OPEN
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Duration

class CircuitBreakerSpec : FunSpec({
    val provider = ProviderId("remote")
    val config = CircuitBreakerConfig(
        slidingWindowSize = 4,
        minimumCalls = 4,
        failureRateThreshold = 0.5,
        openDuration = Duration.ofSeconds(30),
        halfOpenTrialCalls = 2,
    )

    lateinit var clock: MutableClock
    lateinit var transitions: MutableList<Pair<CircuitState, CircuitState>>
    lateinit var breaker: CircuitBreaker

    beforeTest {
        clock = MutableClock()
        transitions = mutableListOf()
        breaker = CircuitBreaker(provider, config, clock) { transitions += it.from to it.to }
    }

    fun CircuitBreaker.record(vararg outcomes: Boolean) = outcomes.forEach { success ->
        val permit = checkNotNull(acquire()) { "call refused in state $state" }
        if (success) onSuccess(permit) else onFailure(permit)
    }

    val ok = true
    val failed = false

    fun open() {
        breaker.record(failed, failed, failed, failed)
        breaker.state shouldBe OPEN
    }

    test("stays closed until the window holds the minimum number of calls") {
        breaker.record(failed, failed, failed)
        breaker.state shouldBe CLOSED
    }

    test("opens when the failure rate reaches the threshold, and then refuses calls") {
        breaker.record(ok, failed, ok, failed)

        breaker.state shouldBe OPEN
        breaker.acquire().shouldBeNull()
        transitions shouldContainExactly listOf(CLOSED to OPEN)
    }

    test("judges the most recent calls only: old successes age out of the window") {
        breaker.record(failed, ok, ok, ok, ok, failed)
        breaker.state shouldBe CLOSED // window: ok ok ok failed → 25%

        breaker.record(failed)
        breaker.state shouldBe OPEN // window: ok ok failed failed → 50%; 3 of 7 overall would not have tripped it
    }

    test("after the open period it lets a limited number of trial calls through") {
        open()
        clock.advance(Duration.ofSeconds(29))
        breaker.acquire().shouldBeNull()

        clock.advance(Duration.ofSeconds(1))
        breaker.state shouldBe HALF_OPEN
        breaker.acquire().shouldNotBeNull()
        breaker.acquire().shouldNotBeNull()
        breaker.acquire().shouldBeNull()
    }

    test("closes with a fresh window when every trial call succeeds") {
        open()
        clock.advance(Duration.ofSeconds(30))

        breaker.record(ok, ok)

        breaker.state shouldBe CLOSED
        breaker.record(failed, failed, failed)
        breaker.state shouldBe CLOSED // the failures from before the outage were forgotten
        transitions shouldContainExactly listOf(CLOSED to OPEN, OPEN to HALF_OPEN, HALF_OPEN to CLOSED)
    }

    test("a failed trial call opens it again for a full open period") {
        open()
        clock.advance(Duration.ofSeconds(30))
        breaker.record(ok, failed)

        breaker.state shouldBe OPEN
        clock.advance(Duration.ofSeconds(29))
        breaker.state shouldBe OPEN
        clock.advance(Duration.ofSeconds(1))
        breaker.state shouldBe HALF_OPEN
    }

    test("a slow call admitted before the circuit opened cannot vote on closing it") {
        val slow = checkNotNull(breaker.acquire())
        open()
        clock.advance(Duration.ofSeconds(30))
        breaker.record(ok)

        breaker.onSuccess(slow)

        breaker.state shouldBe HALF_OPEN // one real trial success out of two; the stale permit did not count
        breaker.record(ok)
        breaker.state shouldBe CLOSED
    }

    test("rejects settings that make no sense") {
        shouldThrow<IllegalArgumentException> { CircuitBreakerConfig(slidingWindowSize = 0) }
        shouldThrow<IllegalArgumentException> { CircuitBreakerConfig(slidingWindowSize = 5, minimumCalls = 6) }
        shouldThrow<IllegalArgumentException> { CircuitBreakerConfig(failureRateThreshold = 0.0) }
        shouldThrow<IllegalArgumentException> { CircuitBreakerConfig(failureRateThreshold = 1.5) }
        shouldThrow<IllegalArgumentException> { CircuitBreakerConfig(openDuration = Duration.ZERO) }
        shouldThrow<IllegalArgumentException> { CircuitBreakerConfig(halfOpenTrialCalls = 0) }
    }
})
