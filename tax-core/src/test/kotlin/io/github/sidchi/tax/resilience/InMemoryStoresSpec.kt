package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.request
import io.github.sidchi.tax.domain.ProductTaxCode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant

class InMemoryStoresSpec : FunSpec({
    val saas = ProductTaxCode("SAAS")
    val snapshot = RateSnapshot(emptyList(), ScriptedProvider.REMOTE, SampleData.defaultDate, Instant.EPOCH)

    context("InMemoryRateCache") {
        test("evicts the least recently used key once full") {
            val cache = InMemoryRateCache(maxEntries = 2)
            val wa = RateKey.of(SampleData.usAddress, saas)
            val ca = RateKey.of(SampleData.caAddress, saas)
            val oregon = RateKey.of(SampleData.orAddress, saas)
            cache.put(wa, snapshot)
            cache.put(ca, snapshot)
            cache.get(wa).shouldNotBeNull() // wa is now more recent than ca

            cache.put(oregon, snapshot)

            cache.size shouldBe 2
            cache.get(ca).shouldBeNull()
            cache.get(wa).shouldNotBeNull()
            cache.get(oregon).shouldNotBeNull()
        }

        test("rejects a non-positive size") {
            shouldThrow<IllegalArgumentException> { InMemoryRateCache(maxEntries = 0) }
        }
    }

    context("InMemoryReconcileQueue") {
        val renewal = request(listOf(line("seat", "10.00")))
        val task = ReconcileTask(
            providerId = ScriptedProvider.REMOTE,
            request = renewal,
            estimate = ScriptedProvider.rules.quote(renewal).copy(estimated = true),
            reason = "HTTP 503",
            enqueuedAt = Instant.EPOCH,
        )

        test("refuses tasks beyond its capacity instead of blocking") {
            val queue = InMemoryReconcileQueue(capacity = 2)

            queue.offer(task).shouldBeTrue()
            queue.offer(task.copy(reason = "second")).shouldBeTrue()
            queue.offer(task.copy(reason = "third")).shouldBeFalse()

            queue.poll(10).map { it.reason } shouldBe listOf("HTTP 503", "second")
            queue.size shouldBe 0
        }

        test("polls at least one task at a time") {
            shouldThrow<IllegalArgumentException> { InMemoryReconcileQueue().poll(0) }
        }
    }
})
