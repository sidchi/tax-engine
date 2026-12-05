package io.github.sidchi.tax.service.lifecycle

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import io.github.sidchi.tax.service.Fixtures
import io.github.sidchi.tax.service.Fixtures.uniqueKey
import io.github.sidchi.tax.service.Fixtures.usd
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant

/** Round-trips the aggregate through the real schema, including the guards the schema and the SQL enforce. */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class JdbcTaxTransactionRepositoryTest(
    @Autowired private val repository: JdbcTaxTransactionRepository,
    @Autowired private val jdbc: JdbcClient,
) {
    private val provider = RuleTableProvider(SampleRuleTable.TABLE)
    private val created = Instant.parse("2026-01-15T10:00:00.123Z")
    private val later = Instant.parse("2026-01-15T11:00:00Z")
    private val seat = LineId("seat")

    private fun quoted(request: TaxRequest = Fixtures.waRequest(), key: IdempotencyKey = uniqueKey()) =
        TaxTransaction.quoted(
            idempotencyKey = key,
            fingerprint = Fingerprint.of(request),
            providerId = provider.id,
            transactionDate = request.transactionDate,
            quote = provider.quote(request),
            now = created,
        )

    @Test
    fun `a quoted transaction reads back equal, by id and by idempotency key`() {
        val transaction = quoted()

        repository.insert(transaction) shouldBe true

        repository.findById(transaction.id) shouldBe transaction
        repository.findByIdempotencyKey(transaction.idempotencyKey) shouldBe transaction
    }

    @Test
    fun `tax-inclusive EUR quotes with per-invoice rounding keep their policy and exact amounts`() {
        val transaction = quoted(Fixtures.deRequest())
        repository.insert(transaction)

        val loaded = repository.findById(transaction.id).shouldNotBeNull()

        loaded shouldBe transaction
        loaded.quote.totalTax shouldBe Fixtures.eur("19.70")
        loaded.quote.jurisdictions.size shouldBe 2
    }

    @Test
    fun `unknown ids and keys are null`() {
        repository.findById(TransactionId.random()).shouldBeNull()
        repository.findByIdempotencyKey(uniqueKey()).shouldBeNull()
    }

    @Test
    fun `a second insert with the same idempotency key is refused and stores nothing`() {
        val first = quoted()
        repository.insert(first) shouldBe true

        val second = quoted(Fixtures.waRequest(seat = "50.00"), first.idempotencyKey)

        repository.insert(second) shouldBe false
        repository.findById(second.id).shouldBeNull()
        repository.findByIdempotencyKey(first.idempotencyKey) shouldBe first
    }

    @Test
    fun `updates bump the version and append refunds as documents`() {
        val transaction = quoted()
        repository.insert(transaction)

        val committed = repository.update(transaction.commit(later))
        committed.version shouldBe 1
        val refunded = repository.update(
            committed
                .refund(IdempotencyKey("r1"), RefundRequest.Lines(listOf(LineRefund(seat, usd("50.00")))), later)
                .refund(IdempotencyKey("r2"), RefundRequest.Full, later),
        )

        refunded.version shouldBe 2
        val loaded = repository.findById(transaction.id).shouldNotBeNull()
        loaded shouldBe refunded
        loaded.status shouldBe TransactionStatus.REFUNDED
        loaded.refunds.map { it.credit.totalTax } shouldBe listOf(usd("5.05"), usd("7.07"))
        loaded.refundedTax shouldBe usd("12.12")
    }

    @Test
    fun `an update from a stale version is rejected and changes nothing`() {
        val transaction = quoted()
        repository.insert(transaction)
        repository.update(transaction.commit(later))

        shouldThrow<OptimisticLockingFailureException> { repository.update(transaction.void(later)) }

        repository.findById(transaction.id).shouldNotBeNull().status shouldBe TransactionStatus.COMMITTED
    }

    @Test
    fun `stored tax documents are append-only`() {
        val transaction = quoted()
        repository.insert(transaction)

        val error = shouldThrow<DataAccessException> {
            jdbc.sql("UPDATE tax_document_levy SET tax = 0 WHERE transaction_id = :id")
                .param("id", transaction.id.value)
                .update()
        }

        error.mostSpecificCause.message shouldContain "append-only"
        repository.findById(transaction.id) shouldBe transaction
    }
}
