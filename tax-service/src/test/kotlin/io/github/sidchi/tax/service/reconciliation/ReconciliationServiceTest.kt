package io.github.sidchi.tax.service.reconciliation

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import io.github.sidchi.tax.reconciliation.AlertSeverity
import io.github.sidchi.tax.reconciliation.AlertSink
import io.github.sidchi.tax.reconciliation.InMemoryProviderLedger
import io.github.sidchi.tax.reconciliation.MismatchKind
import io.github.sidchi.tax.reconciliation.ProviderLedger
import io.github.sidchi.tax.reconciliation.ProviderRecord
import io.github.sidchi.tax.reconciliation.ReconciliationAlert
import io.github.sidchi.tax.reconciliation.Tolerance
import io.github.sidchi.tax.service.Fixtures
import io.github.sidchi.tax.service.Fixtures.uniqueKey
import io.github.sidchi.tax.service.Fixtures.usd
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.github.sidchi.tax.service.lifecycle.JdbcTaxTransactionRepository
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Reconciliation end to end: transactions in PostgreSQL, a provider ledger, stored reports and alerts. Tests share
 * one database, so each uses its own tax point date.
 */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class ReconciliationServiceTest(
    @Autowired private val repository: JdbcTaxTransactionRepository,
    @Autowired private val reports: JdbcReconciliationRepository,
) {
    private val provider = RuleTableProvider(SampleRuleTable.TABLE)
    private val providerId = provider.id
    private val created = Instant.parse("2031-01-01T10:00:00Z")
    private val runAt = Instant.parse("2031-06-02T02:30:00Z")
    private val seat = LineId("seat")

    private val ledger = InMemoryProviderLedger()
    private val alerts = mutableListOf<ReconciliationAlert>()

    private fun serviceAt(
        at: Instant = runAt,
        source: ProviderLedger = ledger,
        settings: ReconciliationSettings = ReconciliationSettings(),
    ) = ReconciliationService(
        repository,
        source,
        reports,
        AlertSink { alerts += it },
        settings,
        Clock.fixed(at, ZoneOffset.UTC),
    )

    private fun quoted(date: LocalDate, estimated: Boolean = false): TaxTransaction {
        val request = Fixtures.waRequest(transactionDate = date)
        val transaction = TaxTransaction.quoted(
            idempotencyKey = uniqueKey(),
            fingerprint = Fingerprint.of(request),
            providerId = providerId,
            transactionDate = date,
            quote = provider.quote(request).copy(estimated = estimated),
            now = created,
        )
        repository.insert(transaction)
        return transaction
    }

    /** A committed transaction on [date]: 100.00 + 19.99 of sample-rate USD tax. */
    private fun committed(date: LocalDate, estimated: Boolean = false): TaxTransaction =
        repository.update(quoted(date, estimated).let { it.commit(created.plusSeconds(60)) })

    private fun ProviderRecord.on(date: LocalDate) = apply { ledger.add(date, this) }

    /** What a provider that agrees with the engine would hold: the transaction's net tax, unless told otherwise. */
    private fun record(transaction: TaxTransaction, tax: Money = transaction.netTax) =
        ProviderRecord(transaction.id, providerId, tax)

    @Test
    fun `finds only committed transactions of the date, including ones refunded since`() {
        val date = LocalDate.of(2031, 2, 1)
        val plain = committed(date)
        val refunded = committed(date).let {
            repository.update(
                it.refund(IdempotencyKey("r"), RefundRequest.Lines(listOf(LineRefund(seat, usd("50.00")))), runAt),
            )
        }
        val neverCommitted = quoted(date)
        val voided = quoted(date).let { repository.update(it.void(runAt)) }
        val otherDay = committed(date.plusYears(1))

        val found = repository.findCommittedByTransactionDate(date).map { it.id }

        found shouldContainExactlyInAnyOrder listOf(plain.id, refunded.id)
        found.contains(neverCommitted.id) shouldBe false
        found.contains(voided.id) shouldBe false
        found.contains(otherDay.id) shouldBe false
    }

    @Test
    fun `books that agree produce a clean stored report and no alert`() {
        val date = LocalDate.of(2031, 2, 2)
        val a = committed(date)
        val b = committed(date)
        record(a).on(date)
        record(b).on(date)

        val report = serviceAt().reconcile(providerId, date)

        report.mismatches shouldBe emptyList()
        report.isClean shouldBe true
        report.matchedCount shouldBe 2
        report.totals.single().committed shouldBe a.netTax + b.netTax
        alerts.shouldBeEmpty()
        reports.findLatest(providerId, date) shouldBe report
    }

    @Test
    fun `every kind of disagreement is stored, in order, and raises one critical alert`() {
        val date = LocalDate.of(2031, 2, 3)
        val missing = committed(date)
        val different = committed(date)
        record(different, different.netTax - usd("0.12")).on(date)
        val stranger = ProviderRecord(TransactionId.random(), providerId, usd("1.00")).on(date)

        val report = serviceAt().reconcile(providerId, date)

        report.mismatches.map { it.kind }.toSet() shouldBe setOf(
            MismatchKind.MISSING_AT_PROVIDER,
            MismatchKind.AMOUNT_DIFFERS,
            MismatchKind.NOT_COMMITTED_LOCALLY,
        )
        report.mismatches.last().transactionId shouldBe stranger.transactionId
        report.matchedCount shouldBe 0
        reports.findLatest(providerId, date) shouldBe report
        alerts.size shouldBe 1
        alerts.single().run {
            severity shouldBe AlertSeverity.CRITICAL
            mismatches shouldBe report.mismatches
            summary shouldContain "3 mismatches for rule-table"
        }
        report.mismatches.first { it.transactionId == missing.id }.providerTax.shouldBeNull()
    }

    @Test
    fun `a refund moves both sides to net tax`() {
        val date = LocalDate.of(2031, 2, 4)
        val refunded = repository.update(
            committed(date).let {
                it.refund(IdempotencyKey("r"), RefundRequest.Lines(listOf(LineRefund(seat, usd("50.00")))), runAt)
            },
        )
        record(refunded).on(date)

        val report = serviceAt().reconcile(providerId, date)

        refunded.netTax shouldBe refunded.quote.totalTax - refunded.refundedTax
        report.isClean shouldBe true
        alerts.shouldBeEmpty()
    }

    @Test
    fun `a difference on an estimate is only a warning`() {
        val date = LocalDate.of(2031, 2, 5)
        val estimate = committed(date, estimated = true)
        record(estimate, estimate.netTax + usd("5.00")).on(date)

        val report = serviceAt().reconcile(providerId, date)

        report.mismatches.single().estimated shouldBe true
        alerts.single().severity shouldBe AlertSeverity.WARNING
    }

    @Test
    fun `a voided transaction the provider still holds is reported as not committed here`() {
        val date = LocalDate.of(2031, 2, 6)
        val voided = repository.update(committed(date).void(runAt))
        record(voided, voided.quote.totalTax).on(date)

        val report = serviceAt().reconcile(providerId, date)

        report.committedCount shouldBe 0
        report.mismatches.single().kind shouldBe MismatchKind.NOT_COMMITTED_LOCALLY
    }

    @Test
    fun `a tolerance setting is honoured`() {
        val date = LocalDate.of(2031, 2, 7)
        val tx = committed(date)
        record(tx, tx.netTax + usd("0.01")).on(date)
        val lenient = ReconciliationSettings(tolerance = Tolerance(1))

        serviceAt().reconcile(providerId, date).isClean shouldBe false
        serviceAt(settings = lenient).reconcile(providerId, date).isClean shouldBe true
    }

    @Test
    fun `reconciling again keeps the history and the latest run wins`() {
        val date = LocalDate.of(2031, 2, 8)
        val tx = committed(date)

        val first = serviceAt(runAt).reconcile(providerId, date)
        record(tx).on(date)
        val second = serviceAt(runAt.plusSeconds(3600)).reconcile(providerId, date)

        first.isClean shouldBe false
        second.isClean shouldBe true
        reports.findLatest(providerId, date) shouldBe second
    }

    @Test
    fun `no report for a date that was never reconciled`() {
        reports.findLatest(providerId, LocalDate.of(2031, 2, 9)).shouldBeNull()
    }

    @Test
    fun `the daily job reconciles yesterday`() {
        val yesterday = LocalDate.of(2031, 6, 1)
        record(committed(yesterday)).on(yesterday)
        val job =
            ReconciliationJob(serviceAt(), provider, AlertSink { alerts += it }, Clock.fixed(runAt, ZoneOffset.UTC))

        job.runDaily()

        reports.findLatest(providerId, yesterday)!!.isClean shouldBe true
    }

    @Test
    fun `a run that cannot fetch the provider's records stores nothing and raises a critical alert`() {
        val date = LocalDate.of(2031, 2, 10)
        committed(date)
        val unreachable = ProviderLedger { _, _ -> error("provider report unavailable") }
        val job = ReconciliationJob(
            serviceAt(source = unreachable),
            provider,
            AlertSink { alerts += it },
            Clock.fixed(runAt, ZoneOffset.UTC),
        )

        job.runFor(date).shouldBeNull()

        reports.findLatest(providerId, date).shouldBeNull()
        alerts.single().run {
            severity shouldBe AlertSeverity.CRITICAL
            summary shouldContain "could not run"
            summary shouldContain "IllegalStateException"
            mismatches.shouldBeEmpty()
        }
    }
}
