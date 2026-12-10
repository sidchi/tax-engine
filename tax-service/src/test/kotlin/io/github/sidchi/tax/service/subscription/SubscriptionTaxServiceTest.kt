package io.github.sidchi.tax.service.subscription

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LifecycleException
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.service.Fixtures
import io.github.sidchi.tax.service.Fixtures.usd
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.github.sidchi.tax.subscription.AddressCorrection
import io.github.sidchi.tax.subscription.BillingCycle
import io.github.sidchi.tax.subscription.BillingInterval
import io.github.sidchi.tax.subscription.BillingRequest
import io.github.sidchi.tax.subscription.ChangeId
import io.github.sidchi.tax.subscription.ChangeStatus
import io.github.sidchi.tax.subscription.InvoiceId
import io.github.sidchi.tax.subscription.PlanChange
import io.github.sidchi.tax.subscription.ServicePeriod
import io.github.sidchi.tax.subscription.SubscriptionException
import io.github.sidchi.tax.subscription.SubscriptionId
import io.github.sidchi.tax.subscription.SubscriptionTerms
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.time.LocalDate
import java.util.Currency
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Subscription events end to end: sample rule-table provider and real PostgreSQL. In April 2026 an address in ZIP
 * 980xx owes 6.5% state + 3.7% city; one in ZIP 992xx owes the state rate only.
 */
@SpringBootTest
@Import(TestcontainersConfiguration::class)
class SubscriptionTaxServiceTest(
    @Autowired private val subscriptions: SubscriptionTaxService,
    @Autowired private val changes: SubscriptionChangeService,
    @Autowired private val transactions: TransactionService,
    @Autowired private val repository: SubscriptionRepository,
) {
    private val plan = LineId("plan")
    private val april = ServicePeriod(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 1))
    private val may = ServicePeriod(april.end, LocalDate.of(2026, 6, 1))
    private val midApril = LocalDate.of(2026, 4, 16)
    private val moved = Address("200 Sample Road", "Sample Valley", "WA", "99200", CountryCode.US)

    private fun terms(address: Address = Fixtures.usAddress) =
        SubscriptionTerms(Currency.getInstance("USD"), address, billTo = null)

    private fun item(price: String) = TaxableLine(plan, ProductTaxCode("SAAS"), usd(price))

    /** Tests share one database, so each uses its own subscription. */
    private fun newSubscription() = SubscriptionId("sub-${UUID.randomUUID()}")

    private fun invoice(
        id: SubscriptionId,
        period: ServicePeriod = april,
        price: String = "20.00",
        invoice: String = "inv-${period.start}",
        address: Address = Fixtures.usAddress,
    ) = BillingRequest(id, InvoiceId(invoice), period, listOf(item(price)), terms(address))

    private fun paid(id: SubscriptionId): TaxTransaction = transactions.commit(subscriptions.bill(invoice(id)).id)

    private fun upgrade(
        id: SubscriptionId,
        change: String = "up",
        price: String = "50.00",
        address: Address = Fixtures.usAddress,
    ) = PlanChange(id, ChangeId(change), terms(address), april, midApril, setOf(plan), listOf(item(price)))

    @Test
    fun `billing an invoice twice quotes it once, and a second invoice for the same days is refused`() {
        val id = newSubscription()
        val first = subscriptions.bill(invoice(id))

        subscriptions.bill(invoice(id)) shouldBe first
        repository.ledger(id).charges shouldHaveSize 1
        shouldThrow<SubscriptionException.AlreadyBilled> { subscriptions.bill(invoice(id, invoice = "other")) }
        shouldThrow<LifecycleException.IdempotencyConflict> {
            subscriptions.bill(invoice(id, period = may, invoice = "inv-${april.start}"))
        }
    }

    @Test
    fun `a voided invoice can be billed again under a new invoice id`() {
        val id = newSubscription()
        transactions.void(subscriptions.bill(invoice(id)).id)

        val retry = subscriptions.bill(invoice(id, invoice = "second-attempt"))

        retry.status shouldBe TransactionStatus.QUOTED
        retry.quote.totalTax shouldBe usd("2.04")
    }

    @Test
    fun `a renewal after a move is taxed at the new address`() {
        val id = newSubscription()
        paid(id)

        val renewal = subscriptions.bill(invoice(id, period = may, address = moved))

        renewal.quote.totalTax shouldBe usd("1.30")
    }

    @Test
    fun `an upgrade quotes first, then credits the old tax and charges the new when committed`() {
        val id = newSubscription()
        val original = paid(id)

        val quoted = subscriptions.quote(upgrade(id))

        quoted.change.status shouldBe ChangeStatus.QUOTED
        quoted.netDue shouldBe usd("16.54")
        // Nothing is credited until the change is committed.
        transactions.find(original.id).refunds shouldHaveSize 0
        subscriptions.quote(upgrade(id)) shouldBe quoted

        val committed = changes.commit(id, ChangeId("up"))

        committed.change.status shouldBe ChangeStatus.COMMITTED
        committed.netDue shouldBe quoted.netDue
        committed.charge?.status shouldBe TransactionStatus.COMMITTED
        transactions.find(original.id).netTax shouldBe usd("1.02")
        changes.commit(id, ChangeId("up")) shouldBe committed
        repository.ledger(id).charges.count { it.supersededOn == midApril } shouldBe 1
        repository.ledger(id).openChangeId.shouldBeNull()
    }

    @Test
    fun `a later change prorates what the earlier change charged`() {
        val id = newSubscription()
        paid(id)
        subscriptions.quote(upgrade(id))
        val upgraded = changes.commit(id, ChangeId("up")).charge!!
        val cancel = PlanChange(
            id,
            ChangeId("cancel"),
            terms(),
            april,
            LocalDate.of(2026, 4, 21),
            end = setOf(plan),
        )

        val cancelled = changes.commit(id, subscriptions.quote(cancel).change.changeId)

        cancelled.charge.shouldBeNull()
        // 10 of the upgrade's 15 days are unused: 16.67 of its 25.00.
        cancelled.credits.getValue(upgraded.id).subtotal shouldBe usd("16.67")
    }

    @Test
    fun `abandoning a change voids its charge and leaves the invoice untouched`() {
        val id = newSubscription()
        val original = paid(id)
        subscriptions.quote(upgrade(id))

        val abandoned = changes.abandon(id, ChangeId("up"))

        abandoned.change.status shouldBe ChangeStatus.ABANDONED
        abandoned.charge?.status shouldBe TransactionStatus.VOIDED
        abandoned.netDue shouldBe usd("0")
        changes.abandon(id, ChangeId("up")) shouldBe abandoned
        shouldThrow<SubscriptionException.ChangeClosed> { changes.commit(id, ChangeId("up")) }
        transactions.find(original.id).netTax shouldBe usd("2.04")
        subscriptions.quote(upgrade(id, change = "retry")).netDue shouldBe usd("16.54")
    }

    @Test
    fun `only one change can be open, and its id cannot be reused for another change`() {
        val id = newSubscription()
        paid(id)
        subscriptions.quote(upgrade(id))

        shouldThrow<SubscriptionException.ChangeInProgress> { subscriptions.quote(upgrade(id, change = "second")) }
        shouldThrow<SubscriptionException.ChangeConflict> { subscriptions.quote(upgrade(id, price = "60.00")) }
        shouldThrow<SubscriptionException.ChangeNotFound> { changes.commit(id, ChangeId("missing")) }
        changes.commit(id, ChangeId("up"))
        shouldThrow<SubscriptionException.ChangeClosed> { changes.abandon(id, ChangeId("up")) }
    }

    @Test
    fun `commit resumes after a crash part-way and does not credit twice`() {
        val id = newSubscription()
        val original = paid(id)
        val quoted = subscriptions.quote(upgrade(id))
        val change = quoted.change
        // The state a crash leaves after the claim, the charge commit and the credit, before completion.
        repository.move(change, ChangeStatus.QUOTED, ChangeStatus.APPLYING)
        transactions.commit(change.chargeTransactionId!!)
        transactions.refund(original.id, change.refundKey, change.pendingRefund(transactions.find(original.id))!!)
        shouldThrow<SubscriptionException.ChangeClosed> { changes.abandon(id, change.changeId) }

        val committed = changes.commit(id, change.changeId)

        committed.change.status shouldBe ChangeStatus.COMMITTED
        committed.netDue shouldBe quoted.netDue
        transactions.find(original.id).refunds shouldHaveSize 1
    }

    @Test
    fun `a refund issued while a change is open reduces its credit`() {
        val id = newSubscription()
        val original = paid(id)
        subscriptions.quote(upgrade(id))
        val goodwill = RefundRequest.Lines(listOf(LineRefund(plan, usd("17.00"))))
        transactions.refund(original.id, IdempotencyKey("goodwill"), goodwill)

        val committed = changes.commit(id, ChangeId("up"))

        committed.credits.getValue(original.id).subtotal shouldBe usd("3.00")
        transactions.find(original.id).status shouldBe TransactionStatus.REFUNDED
    }

    @Test
    fun `an address correction credits the invoice and charges it again as of its original tax point`() {
        val id = newSubscription()
        val wrong = paid(id)
        val correction = AddressCorrection(id, ChangeId("fix"), terms(moved), wrong.id)

        subscriptions.quote(correction).netDue shouldBe usd("-0.74")
        val committed = changes.commit(id, ChangeId("fix"))

        committed.charge?.transactionDate shouldBe april.start
        committed.charge?.quote?.totalTax shouldBe usd("1.30")
        transactions.find(wrong.id).status shouldBe TransactionStatus.REFUNDED
        // The corrected charge now stands for April, so April still cannot be billed twice.
        shouldThrow<SubscriptionException.AlreadyBilled> { subscriptions.bill(invoice(id, invoice = "again")) }
    }

    @Test
    fun `a trial converts on a new billing anchor, taxed with that day's rates and address`() {
        val id = newSubscription()
        val signup = LocalDate.of(2026, 3, 18)
        val conversion = signup.plusDays(14)
        val trial = subscriptions.bill(invoice(id, ServicePeriod(signup, conversion), price = "0.00"))
        transactions.commit(trial.id)

        val firstPaid = BillingCycle(conversion, BillingInterval.MONTHLY).period(0)
        val converted = subscriptions.bill(invoice(id, firstPaid))

        trial.quote.totalTax shouldBe usd("0")
        // The sample city rate changed on 1 April: 3.7% on conversion, not the 3.6% in force at sign-up.
        converted.quote.totalTax shouldBe usd("2.04")
    }

    @Test
    fun `concurrent changes leave exactly one open`() {
        val id = newSubscription()
        paid(id)

        val results = concurrently(6) { index -> subscriptions.quote(upgrade(id, change = "race-$index")) }

        results.count { it.isSuccess } shouldBe 1
        results.mapNotNull { it.exceptionOrNull() }
            .forEach { (it is SubscriptionException.ChangeInProgress) shouldBe true }
    }

    @Test
    fun `concurrent invoices for the same days record exactly one charge`() {
        val id = newSubscription()

        val results = concurrently(6) { index -> subscriptions.bill(invoice(id, invoice = "race-$index")) }

        results.count { it.isSuccess } shouldBe 1
        results.mapNotNull { it.exceptionOrNull() }
            .forEach { (it is SubscriptionException.AlreadyBilled) shouldBe true }
        repository.ledger(id).charges shouldHaveSize 1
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
