package io.github.sidchi.tax.resilience

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.time.Duration
import java.util.Random

class RetryPolicySpec : FunSpec({
    val policy = RetryPolicy(
        maxAttempts = 5,
        initialBackoff = Duration.ofMillis(100),
        maxBackoff = Duration.ofSeconds(1),
        multiplier = 2.0,
    )

    test("the backoff ceiling grows exponentially per retry and is capped at maxBackoff") {
        val ceilings = (1..6).map { policy.backoffCeiling(it).toMillis() }
        ceilings shouldContainExactly listOf(100L, 200L, 400L, 800L, 1000L, 1000L)
        policy.backoffCeiling(200) shouldBe Duration.ofSeconds(1)
    }

    test("full jitter: every backoff lies between zero and the ceiling") {
        checkAll(Arb.int(1..30), Arb.long()) { retry, seed ->
            val backoff = policy.backoff(retry, Random(seed))
            backoff shouldBeGreaterThanOrEqualTo Duration.ZERO
            backoff shouldBeLessThanOrEqualTo policy.backoffCeiling(retry)
        }
    }

    test("jitter actually spreads retries out instead of synchronizing them") {
        val random = Random(7)
        val backoffs = List(50) { policy.backoff(3, random) }.toSet()
        (backoffs.size > 40) shouldBe true
    }

    test("a zero initial backoff retries immediately") {
        RetryPolicy(initialBackoff = Duration.ZERO).backoff(3, Random(1)) shouldBe Duration.ZERO
    }

    test("NONE makes a single attempt") {
        RetryPolicy.NONE.maxAttempts shouldBe 1
    }

    test("rejects settings that make no sense") {
        shouldThrow<IllegalArgumentException> { RetryPolicy(maxAttempts = 0) }
        shouldThrow<IllegalArgumentException> { RetryPolicy(initialBackoff = Duration.ofMillis(-1)) }
        shouldThrow<IllegalArgumentException> {
            RetryPolicy(initialBackoff = Duration.ofSeconds(2), maxBackoff = Duration.ofSeconds(1))
        }
        shouldThrow<IllegalArgumentException> { RetryPolicy(multiplier = 0.5) }
        shouldThrow<IllegalArgumentException> { RetryPolicy(maxElapsed = Duration.ZERO) }
        shouldThrow<IllegalArgumentException> { policy.backoffCeiling(0) }
    }
})
