package io.github.sidchi.tax.service.resilience

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import io.github.sidchi.tax.resilience.CachedRateFallbackProvider
import io.github.sidchi.tax.resilience.CircuitState
import io.github.sidchi.tax.resilience.InMemoryRateCache
import io.github.sidchi.tax.resilience.InMemoryReconcileQueue
import io.github.sidchi.tax.resilience.ReconcileOutcome
import io.github.sidchi.tax.resilience.Reconciler
import io.github.sidchi.tax.resilience.ResilientTaxProvider
import io.github.sidchi.tax.service.Fixtures
import io.github.sidchi.tax.service.Fixtures.uniqueKey
import io.github.sidchi.tax.service.Fixtures.usd
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.github.sidchi.tax.service.lifecycle.TaxTransactionRepository
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

/** The resilience stack as wired by default, and an outage bridged end to end through the real database. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class ResilienceIntegrationTest(
    @Autowired private val taxProvider: TaxProvider,
    @Autowired private val resilient: ResilientTaxProvider,
    @Autowired private val job: ReconcileJob,
    @Autowired private val repository: TaxTransactionRepository,
    @Autowired private val clock: Clock,
) {
    /** The sample rule table, unless told to be down. */
    private class FlakyProvider : TaxProvider {
        private val rules = RuleTableProvider(SampleRuleTable.TABLE)
        val down = AtomicBoolean(false)

        override val id: ProviderId get() = rules.id

        override fun quote(request: TaxRequest): TaxQuote =
            if (down.get()) throw TaxProviderException.Unavailable(id, "simulated outage") else rules.quote(request)
    }

    @Test
    fun `the service quotes through the fallback, over the resilient provider, over the rule table`() {
        taxProvider.shouldBeInstanceOf<CachedRateFallbackProvider>()
        taxProvider.id shouldBe RuleTableProvider.DEFAULT_ID
        resilient.breaker.state shouldBe CircuitState.CLOSED
        job.runOnce().shouldBeEmpty()
    }

    @Test
    fun `an outage is bridged by an estimate that is stored, flagged, refundable and later confirmed`() {
        val upstream = FlakyProvider()
        val queue = InMemoryReconcileQueue()
        val service = TransactionService(
            CachedRateFallbackProvider(upstream, InMemoryRateCache(), queue, clock),
            repository,
            clock,
        )
        service.quote(uniqueKey(), Fixtures.waRequest()).quote.estimated shouldBe false

        upstream.down.set(true)
        val renewal = service.quote(uniqueKey(), Fixtures.waRequest(seat = "200.00"))

        renewal.quote.estimated shouldBe true
        renewal.quote.totalTax shouldBe usd("22.22") // 200.00 → 13.00 + 7.20; 19.99 → 1.30 + 0.72
        repository.findById(renewal.id).shouldNotBeNull().quote shouldBe renewal.quote

        service.commit(renewal.id)
        val refunded = service.refund(renewal.id, IdempotencyKey("refund-1"), RefundRequest.Full)
        val credit = refunded.refunds.single().credit
        credit.estimated shouldBe true
        repository.findById(renewal.id).shouldNotBeNull().refunds.single().credit shouldBe credit

        upstream.down.set(false)
        val outcome = Reconciler(upstream, queue).runOnce().single()
        outcome.shouldBeInstanceOf<ReconcileOutcome.Confirmed>()
        outcome.task.estimate shouldBe renewal.quote
    }

    @Test
    fun `without cached rates for the address, an outage still fails the quote`() {
        val upstream = FlakyProvider().apply { down.set(true) }
        val service = TransactionService(
            CachedRateFallbackProvider(upstream, InMemoryRateCache(), InMemoryReconcileQueue(), clock),
            repository,
            clock,
        )

        shouldThrow<TaxProviderException.Unavailable> { service.quote(uniqueKey(), Fixtures.waRequest()) }
    }
}
