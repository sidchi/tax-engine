package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.line
import io.github.sidchi.tax.SampleData.request
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.provider.TaxProviderException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.time.Duration
import java.time.LocalDate

class CachedRateFallbackProviderSpec : FunSpec({
    lateinit var clock: MutableClock
    lateinit var remote: ScriptedProvider
    lateinit var cache: InMemoryRateCache
    lateinit var queue: InMemoryReconcileQueue
    lateinit var provider: CachedRateFallbackProvider

    beforeTest {
        clock = MutableClock()
        remote = ScriptedProvider()
        cache = InMemoryRateCache()
        queue = InMemoryReconcileQueue()
        provider = CachedRateFallbackProvider(remote, cache, queue, clock, maxAge = Duration.ofDays(7))
    }

    // Two SaaS seats in the sample WA city: state + city levies on each line.
    val checkout = request(listOf(line("seat-1", "100.00"), line("seat-2", "19.99")))

    test("passes the provider's answers through and learns their rates") {
        remote.thenAnswer()

        val answer = provider.quote(checkout)

        answer shouldBe ScriptedProvider.rules.quote(checkout)
        answer.estimated.shouldBeFalse()
        provider.id shouldBe remote.id
        cache.size shouldBe 1 // both lines sell SAAS to the same address
    }

    test("while the provider is unavailable, estimates from learned rates and queues the estimate") {
        remote.thenAnswer().thenFail { remote.unavailable("circuit breaker is open") }
        val answer = provider.quote(checkout)
        clock.advance(Duration.ofHours(2))

        // A different checkout for the same product at the same address: the rates carry over, the amounts do not.
        val renewal = request(listOf(line("seat", "250.00")))
        val estimate = provider.quote(renewal)

        estimate.estimated.shouldBeTrue()
        estimate shouldBe ScriptedProvider.rules.quote(renewal).copy(estimated = true)
        estimate.jurisdictions.map { it.levy } shouldBe answer.jurisdictions.map { it.levy }
        val task = queue.poll(10).single()
        task.providerId shouldBe remote.id
        task.request shouldBe renewal
        task.estimate shouldBe estimate
        task.reason shouldBe "circuit breaker is open"
        task.enqueuedAt shouldBe clock.instant()
    }

    test("an exempt answer is an observation too: it estimates zero tax, not a failure") {
        val oregon = request(listOf(line("seat", "100.00")), shipTo = SampleData.orAddress)
        remote.thenAnswer().thenFail()
        provider.quote(oregon).totalTax shouldBe usd("0.00")

        val estimate = provider.quote(oregon)

        estimate.estimated.shouldBeTrue()
        estimate.totalTax shouldBe usd("0.00")
    }

    test("matches addresses regardless of case and stray spaces in city, region and postal code") {
        remote.thenAnswer().thenFail()
        provider.quote(checkout)
        val shouty = SampleData.usAddress.copy(city = " SAMPLEVILLE ", region = "wa", postalCode = "980 00")

        provider.quote(request(listOf(line("seat", "5.00")), shipTo = shouty)).estimated.shouldBeTrue()
    }

    context("fails closed, rethrowing the original failure, when it cannot estimate every line") {
        fun outage(): TaxProviderException.Unavailable = remote.unavailable("connect timed out")

        test("a product never seen at this address") {
            val failure = outage()
            remote.thenAnswer().thenFail { failure }
            provider.quote(checkout)
            val mixed = request(listOf(line("seat", "10.00"), line("book", "10.00", taxCode = "DIGITAL.EBOOK")))

            shouldThrow<TaxProviderException.Unavailable> { provider.quote(mixed) } shouldBeSameInstanceAs failure
            queue.size shouldBe 0
        }

        test("a neighboring city with the same ZIP code") {
            remote.thenAnswer().thenFail()
            provider.quote(checkout)
            val neighbor = SampleData.usAddress.copy(city = "Otherville")

            shouldThrow<TaxProviderException.Unavailable> { provider.quote(request(checkout.lines, shipTo = neighbor)) }
        }

        test("rates older than maxAge") {
            remote.thenAnswer().thenFail()
            provider.quote(checkout)
            clock.advance(Duration.ofDays(7).plusSeconds(1))

            shouldThrow<TaxProviderException.Unavailable> { provider.quote(checkout) }
        }

        test("rates observed for a tax point in another month, which may predate a rate change") {
            remote.thenAnswer().thenFail()
            provider.quote(checkout)
            val nextMonth = request(checkout.lines, date = LocalDate.of(2026, 2, 1))

            shouldThrow<TaxProviderException.Unavailable> { provider.quote(nextMonth) }
        }

        test("a line that was free last time, because a zero amount says nothing about taxability") {
            remote.thenAnswer().thenFail()
            provider.quote(request(listOf(line("trial", "0.00"))))

            shouldThrow<TaxProviderException.Unavailable> { provider.quote(request(listOf(line("seat", "9.00")))) }
        }
    }

    test("only unavailability falls back; a rejected request is rethrown as is") {
        val rejected = TaxProviderException.Rejected(remote.id, "address not found")
        remote.thenAnswer().thenFail { rejected }
        provider.quote(checkout)

        shouldThrow<TaxProviderException.Rejected> { provider.quote(checkout) } shouldBeSameInstanceAs rejected
    }

    test("never learns from an estimate, so estimates cannot feed on each other") {
        remote.then { ScriptedProvider.rules.quote(it).copy(estimated = true) }.thenFail()
        provider.quote(checkout)

        shouldThrow<TaxProviderException.Unavailable> { provider.quote(checkout) }
        cache.size shouldBe 0
    }

    test("a full reconcile queue does not fail the checkout") {
        val tiny = InMemoryReconcileQueue(capacity = 1)
        val fallback = CachedRateFallbackProvider(remote, cache, tiny, clock)
        remote.thenAnswer().thenFail(times = 2)
        fallback.quote(checkout)

        repeat(2) { fallback.quote(checkout).estimated.shouldBeTrue() }
        tiny.size shouldBe 1
    }

    test("rejects a non-positive maxAge") {
        shouldThrow<IllegalArgumentException> {
            CachedRateFallbackProvider(remote, cache, queue, clock, maxAge = Duration.ZERO)
        }
    }

    test("rate keys keep street lines out") {
        val key = RateKey.of(SampleData.usAddress, checkout.lines.first().taxCode)
        key.toString().contains(SampleData.usAddress.line1).shouldBeFalse()
    }
})
