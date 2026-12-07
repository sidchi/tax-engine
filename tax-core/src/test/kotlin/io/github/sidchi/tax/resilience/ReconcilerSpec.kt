package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.request
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.TaxProviderException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant

class ReconcilerSpec : FunSpec({
    lateinit var remote: ScriptedProvider
    lateinit var queue: InMemoryReconcileQueue
    lateinit var reconciler: Reconciler

    beforeTest {
        remote = ScriptedProvider()
        queue = InMemoryReconcileQueue()
        reconciler = Reconciler(remote, queue, maxAttempts = 3)
    }

    val renewal = request(listOf(line("seat", "100.00")))

    fun task(request: TaxRequest = renewal, attempts: Int = 0) = ReconcileTask(
        providerId = remote.id,
        request = request,
        estimate = ScriptedProvider.rules.quote(request).copy(estimated = true),
        reason = "HTTP 503",
        enqueuedAt = Instant.parse("2026-01-15T10:00:00Z"),
        attempts = attempts,
    )

    test("confirms an estimate the provider now agrees with") {
        queue.offer(task())
        remote.thenAnswer()

        val outcome = reconciler.runOnce().single()

        outcome shouldBe ReconcileOutcome.Confirmed(task())
        queue.size shouldBe 0
    }

    test("reports drift, signed so that a positive difference means the estimate undercharged") {
        queue.offer(task())
        // The provider now also applies a (synthetic) district levy the cached rates did not have.
        val district = SampleData.levy(JurisdictionLevel.DISTRICT, "US-WA-SAMPLE-DISTRICT", "0.5")
        remote.then { request ->
            val cached = task().estimate.lines.single().jurisdictions.map { it.levy }
            QuoteCalculator.calculate(request, mapOf(request.lines.single().id to cached + district))
        }

        val outcome = reconciler.runOnce().single().shouldBeInstanceOf<ReconcileOutcome.Drifted>()

        outcome.difference shouldBe usd("0.50")
    }

    test("puts the task back while the provider is still unavailable, counting the attempt") {
        queue.offer(task())
        remote.thenFail()

        val outcome = reconciler.runOnce().single().shouldBeInstanceOf<ReconcileOutcome.Deferred>()

        outcome.reason shouldBe "HTTP 503"
        queue.poll(10).single().attempts shouldBe 1
    }

    test("an estimated answer is not a confirmation") {
        queue.offer(task())
        remote.then { ScriptedProvider.rules.quote(it).copy(estimated = true) }

        reconciler.runOnce().single().shouldBeInstanceOf<ReconcileOutcome.Deferred>()
    }

    test("gives up after maxAttempts so one bad request cannot circulate forever") {
        queue.offer(task(attempts = 2))
        remote.thenFail()

        val outcome = reconciler.runOnce().single().shouldBeInstanceOf<ReconcileOutcome.Abandoned>()

        outcome.reason shouldContain "after 3 attempts"
        queue.size shouldBe 0
    }

    test("abandons a task the provider refuses outright") {
        queue.offer(task())
        remote.thenFail { TaxProviderException.Rejected(remote.id, "address not found") }

        val outcome = reconciler.runOnce().single().shouldBeInstanceOf<ReconcileOutcome.Abandoned>()

        outcome.reason shouldContain "address not found"
    }

    test("works through at most one batch per run, oldest first") {
        val first = task(request(listOf(line("a", "1.00"))))
        val second = task(request(listOf(line("b", "2.00"))))
        queue.offer(first)
        queue.offer(second)
        remote.thenAnswer()

        reconciler.runOnce(batchSize = 1).map { it.task } shouldBe listOf(first)
        queue.poll(10) shouldBe listOf(second)
        reconciler.runOnce().shouldBeEmpty()
    }

    test("only estimated quotes can be queued") {
        shouldThrow<IllegalArgumentException> { task().copy(estimate = ScriptedProvider.rules.quote(renewal)) }
    }
})
