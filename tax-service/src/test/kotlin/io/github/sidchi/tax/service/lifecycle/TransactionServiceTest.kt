package io.github.sidchi.tax.service.lifecycle

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LifecycleException
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.service.Fixtures
import io.github.sidchi.tax.service.Fixtures.uniqueKey
import io.github.sidchi.tax.service.Fixtures.usd
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The lifecycle end to end: sample rule-table provider, real PostgreSQL, concurrent callers. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class TransactionServiceTest(
    @Autowired private val service: TransactionService,
    @Autowired private val jdbc: JdbcClient,
) {
    private val seat = LineId("seat")

    private fun refundSeat(amount: String) = RefundRequest.Lines(listOf(LineRefund(seat, usd(amount))))

    private fun rowsWithKey(key: IdempotencyKey): Long =
        jdbc.sql("SELECT COUNT(*) FROM tax_transaction WHERE idempotency_key = :key")
            .param("key", key.value)
            .query(Long::class.javaObjectType)
            .single()

    @Test
    fun `quote, commit, partial refund and full refund leave the right tax at every step`() {
        val quoted = service.quote(uniqueKey(), Fixtures.waRequest())
        quoted.status shouldBe TransactionStatus.QUOTED
        quoted.quote.totalTax shouldBe usd("12.12")

        val committed = service.commit(quoted.id)
        committed.netTax shouldBe usd("12.12")

        val partial = service.refund(quoted.id, IdempotencyKey("r1"), refundSeat("50.00"))
        partial.status shouldBe TransactionStatus.PARTIALLY_REFUNDED
        partial.netTax shouldBe usd("7.07")

        val refunded = service.refund(quoted.id, IdempotencyKey("r2"), RefundRequest.Full)
        refunded.status shouldBe TransactionStatus.REFUNDED
        refunded.netTax shouldBe usd("0.00")

        service.find(quoted.id) shouldBe refunded
    }

    @Test
    fun `retrying a quote with the same key returns the stored transaction`() {
        val key = uniqueKey()
        val first = service.quote(key, Fixtures.waRequest())

        service.quote(key, Fixtures.waRequest()) shouldBe first
        rowsWithKey(key) shouldBe 1
    }

    @Test
    fun `reusing a quote key for a different request is a conflict`() {
        val key = uniqueKey()
        service.quote(key, Fixtures.waRequest())

        shouldThrow<LifecycleException.IdempotencyConflict> { service.quote(key, Fixtures.waRequest(seat = "99.00")) }
    }

    @Test
    fun `retried commits, voids and refunds do not write again`() {
        val id = service.quote(uniqueKey(), Fixtures.waRequest()).id
        val committed = service.commit(id)

        service.commit(id) shouldBe committed
        val refunded = service.refund(id, IdempotencyKey("r1"), refundSeat("10.00"))
        service.refund(id, IdempotencyKey("r1"), refundSeat("10.00")) shouldBe refunded
        refunded.version shouldBe committed.version + 1

        val other = service.commit(service.quote(uniqueKey(), Fixtures.waRequest()).id)
        val voided = service.void(other.id)
        service.void(other.id) shouldBe voided
    }

    @Test
    fun `lifecycle rules are enforced through the service`() {
        val id = service.quote(uniqueKey(), Fixtures.waRequest()).id

        shouldThrow<LifecycleException.IllegalTransition> {
            service.refund(id, IdempotencyKey("r1"), RefundRequest.Full)
        }
        service.void(id).status shouldBe TransactionStatus.VOIDED
        shouldThrow<LifecycleException.IllegalTransition> { service.commit(id) }
        shouldThrow<LifecycleException.NotFound> { service.commit(TransactionId.random()) }
    }

    @Test
    fun `provider failures surface as provider exceptions and store nothing`() {
        val key = uniqueKey()

        shouldThrow<TaxProviderException.UnsupportedAddress> {
            service.quote(key, Fixtures.waRequest(address = Fixtures.jpAddress))
        }
        rowsWithKey(key) shouldBe 0
    }

    @Test
    fun `concurrent quotes with one key store one transaction and all callers get it`() {
        val key = uniqueKey()

        val results = concurrently(8) { service.quote(key, Fixtures.waRequest()) }

        results.map { it.getOrThrow().id }.toSet() shouldHaveSize 1
        rowsWithKey(key) shouldBe 1
    }

    @Test
    fun `concurrent refunds never credit more than was charged`() {
        // seat 100.00 can be refunded at most four times at 25.00; eight callers race for it.
        val id = service.quote(uniqueKey(), Fixtures.waRequest()).id
        service.commit(id)

        val results = concurrently(8) { index ->
            service.refund(id, IdempotencyKey("race-$index"), refundSeat("25.00"))
        }

        // Losers either found the line used up or, rarely, ran out of optimistic-lock retries; nothing else.
        val expectedFailures = listOf(
            LifecycleException.InvalidRefund::class,
            LifecycleException.IllegalTransition::class,
            OptimisticLockingFailureException::class,
        )
        results.mapNotNull { it.exceptionOrNull() }.forEach { it::class shouldBeIn expectedFailures }
        val succeeded = results.count { it.isSuccess }
        succeeded shouldBeGreaterThan 0
        val settled = service.find(id)
        settled.refunds shouldHaveSize succeeded
        settled.refunds.map { it.sequence } shouldContainExactly (1..succeeded).toList()
        settled.refundableAmount(seat) shouldBe usd("100.00") - usd("25.00") * succeeded.toBigDecimal()
        // Cumulative rounding of 6.50 + 3.60: 1.63 + 0.90, then 3.25 + 1.80, 4.88 + 2.70, 6.50 + 3.60.
        val creditedAfter = listOf("2.53", "5.05", "7.58", "10.10")
        settled.refundedTax shouldBe usd(creditedAfter[succeeded - 1])
    }

    /** Runs [block] on [threads] threads released at the same instant; returns each outcome in index order. */
    private fun <T> concurrently(threads: Int, block: (Int) -> T): List<Result<T>> {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map { index ->
                pool.submit(
                    Callable {
                        start.await()
                        runCatching { block(index) }
                    },
                )
            }
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
