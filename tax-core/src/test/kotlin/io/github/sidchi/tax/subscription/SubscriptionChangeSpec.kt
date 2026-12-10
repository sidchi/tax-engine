package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.subscription.SubscriptionFixtures.april
import io.github.sidchi.tax.subscription.SubscriptionFixtures.billed
import io.github.sidchi.tax.subscription.SubscriptionFixtures.committed
import io.github.sidchi.tax.subscription.SubscriptionFixtures.midApril
import io.github.sidchi.tax.subscription.SubscriptionFixtures.now
import io.github.sidchi.tax.subscription.SubscriptionFixtures.plan
import io.github.sidchi.tax.subscription.SubscriptionFixtures.subscription
import io.github.sidchi.tax.subscription.SubscriptionFixtures.terms
import io.github.sidchi.tax.subscription.SubscriptionFixtures.upgrade
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.util.Currency

class SubscriptionChangeSpec : FunSpec({
    /** The change a plan for [request] would store, with its new charge already quoted. */
    fun changeFor(request: PlanChange, positions: List<ChargePosition>): Pair<SubscriptionChange, TaxTransaction> {
        val planned = SubscriptionPlanner.planChange(request, positions)
        val charge = committed(checkNotNull(planned.charge), "new")
        val change = SubscriptionChange(
            subscriptionId = subscription,
            changeId = request.changeId,
            fingerprint = Fingerprint.of(request),
            status = ChangeStatus.QUOTED,
            effectiveDate = planned.effectiveDate,
            currency = Currency.getInstance("USD"),
            chargeTransactionId = charge.id,
            lines = planned.lines,
        )
        return change to charge
    }

    test("an upgrade nets the new tax against the tax actually charged on the unused days") {
        val positions = billed()
        val original = positions.single().transaction
        val (change, charge) = changeFor(upgrade(), positions)

        val credit = checkNotNull(change.creditOn(original, now))
        val quote = ChangeQuote(change, charge, mapOf(original.id to credit))

        // Credit: 10.00 + half of 1.30 and 0.74. Charge: 25.00 + 1.63 + 0.93.
        credit.totalTax shouldBe usd("1.02")
        charge.quote.totalTax shouldBe usd("2.56")
        quote.netDue shouldBe usd("16.54")
    }

    test("after a move, the old tax comes back from the old city and the new charge goes to the new address") {
        val positions = billed()
        val original = positions.single().transaction
        val (change, charge) = changeFor(upgrade(terms = terms(SampleData.waOutsideCityAddress)), positions)

        val credit = checkNotNull(change.creditOn(original, now))

        credit.jurisdictions.map { it.levy.jurisdiction.code } shouldBe listOf("US-WA", "US-WA-SAMPLE-CITY")
        charge.quote.jurisdictions.map { it.levy.jurisdiction.code } shouldBe listOf("US-WA")
        ChangeQuote(change, charge, mapOf(original.id to credit)).netDue shouldBe usd("15.61")
    }

    test("a downgrade comes out negative: the customer is owed the difference") {
        val positions = billed()
        val original = positions.single().transaction
        val (change, charge) = changeFor(upgrade(price = "10.00"), positions)

        val quote = ChangeQuote(change, charge, mapOf(original.id to checkNotNull(change.creditOn(original, now))))

        quote.netDue shouldBe usd("-5.50")
        quote.copy(change = change.copy(status = ChangeStatus.ABANDONED), credits = emptyMap()).netDue shouldBe usd("0")
    }

    test("the preview equals the credit issued, and an issued credit is not pending again") {
        val positions = billed()
        val original = positions.single().transaction
        val (change, _) = changeFor(upgrade(), positions)

        val refunded = original.refund(change.refundKey, checkNotNull(change.pendingRefund(original)), now)

        change.pendingRefund(refunded).shouldBeNull()
        change.creditOn(refunded, now) shouldBe change.creditOn(original, now)
    }

    test("a refund or void made after quoting shrinks the credit instead of breaking the commit") {
        val positions = billed()
        val original = positions.single().transaction
        val (change, _) = changeFor(upgrade(), positions)
        val goodwill = original.refund(
            IdempotencyKey("sorry"),
            RefundRequest.Lines(listOf(LineRefund(plan, usd("17.00")))),
            now,
        )

        checkNotNull(change.pendingRefund(goodwill)).lines.single().amount shouldBe usd("3.00")
        change.pendingRefund(original.void(now)).shouldBeNull()
        change.pendingRefund(original.refund(IdempotencyKey("all"), RefundRequest.Full, now)).shouldBeNull()
    }

    test("a change fingerprint covers everything that affects it") {
        Fingerprint.of(upgrade()) shouldBe Fingerprint.of(upgrade(price = "50.0"))
        Fingerprint.of(upgrade()) shouldNotBe Fingerprint.of(upgrade(price = "51.00"))
        Fingerprint.of(upgrade()) shouldNotBe Fingerprint.of(upgrade(effective = april.start))
        Fingerprint.of(upgrade()) shouldNotBe
            Fingerprint.of(upgrade(terms = terms(SampleData.waOutsideCityAddress)))
        val correction = AddressCorrection(subscription, ChangeId("up"), terms(), billed().single().transaction.id)
        Fingerprint.of(upgrade(effective = midApril)) shouldNotBe Fingerprint.of(correction)
    }
})
