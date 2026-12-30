package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.subscription.SubscriptionFixtures.addon
import io.github.sidchi.tax.subscription.SubscriptionFixtures.april
import io.github.sidchi.tax.subscription.SubscriptionFixtures.billed
import io.github.sidchi.tax.subscription.SubscriptionFixtures.committed
import io.github.sidchi.tax.subscription.SubscriptionFixtures.item
import io.github.sidchi.tax.subscription.SubscriptionFixtures.midApril
import io.github.sidchi.tax.subscription.SubscriptionFixtures.now
import io.github.sidchi.tax.subscription.SubscriptionFixtures.plan
import io.github.sidchi.tax.subscription.SubscriptionFixtures.positions
import io.github.sidchi.tax.subscription.SubscriptionFixtures.quoted
import io.github.sidchi.tax.subscription.SubscriptionFixtures.subscription
import io.github.sidchi.tax.subscription.SubscriptionFixtures.terms
import io.github.sidchi.tax.subscription.SubscriptionFixtures.upgrade
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class SubscriptionPlannerSpec : FunSpec({
    val may = ServicePeriod(april.end, LocalDate.of(2026, 6, 1))

    context("upgrades, downgrades and cancellations") {
        test("an upgrade credits the unused old plan and charges the new one for the rest of the period") {
            val positions = billed()

            val change = SubscriptionPlanner.planChange(upgrade(), positions)

            change.lines.map { it.lineId to it.credit } shouldContainExactly listOf(plan to usd("10.00"))
            change.chargeService shouldBe ServicePeriod(midApril, april.end)
            val charge = checkNotNull(change.charge)
            charge.transactionDate shouldBe midApril
            charge.lines.single().unitPrice shouldBe usd("25.00")
        }

        test("ending an item without starting one is a cancellation: credit only") {
            val cancel = PlanChange(subscription, ChangeId("c"), terms(), april, midApril, end = setOf(plan))

            val change = SubscriptionPlanner.planChange(cancel, billed())

            change.charge.shouldBeNull()
            change.lines.single().credit shouldBe usd("10.00")
        }

        test("adding an item charges it pro rata and leaves the others alone") {
            val add = PlanChange(
                subscription,
                ChangeId("a"),
                terms(),
                april,
                midApril,
                start = listOf(item(addon, "8.00")),
            )

            val change = SubscriptionPlanner.planChange(add, billed())

            change.lines shouldContainExactly emptyList()
            checkNotNull(change.charge).lines.single().unitPrice shouldBe usd("4.00")
        }

        test("a second change in the period prorates the first change's charge over its own days") {
            val first = SubscriptionPlanner.planChange(upgrade(), billed())
            val newCharge = committed(checkNotNull(first.charge), "first")
            val old = billed().map { it.copy(charge = it.charge.copy(supersededOn = midApril)) }
            val positions = old + positions(newCharge, listOf(item(plan, "25.00")), first.chargeService)
            // 21 April: 10 of the 15 days paid by the upgrade are unused.
            val second = upgrade(price = "20.00", effective = LocalDate.of(2026, 4, 21))

            val change = SubscriptionPlanner.planChange(second, positions)

            change.lines.single().transactionId shouldBe newCharge.id
            change.lines.single().credit shouldBe usd("16.67")
            checkNotNull(change.charge).lines.single().unitPrice shouldBe usd("6.67")
        }

        test("an earlier goodwill refund caps the credit at what is still refundable") {
            val original = billed().single()
            val goodwill = original.transaction.refund(
                IdempotencyKey("sorry"),
                RefundRequest.Lines(listOf(LineRefund(plan, usd("15.00")))),
                now,
            )

            val change = SubscriptionPlanner.planChange(upgrade(), listOf(original.copy(transaction = goodwill)))

            change.lines.single().credit shouldBe usd("5.00")
        }

        test("tax-inclusive prices are credited in tax-inclusive terms") {
            val inclusive = terms(pricing = PricingMode.TAX_INCLUSIVE)

            val change = SubscriptionPlanner.planChange(upgrade(terms = inclusive), billed(terms = inclusive))

            change.lines.single().credit shouldBe usd("10.00")
        }

        test("credits and charges must be priced the same way to be netted") {
            shouldThrow<SubscriptionException.Mismatch> {
                SubscriptionPlanner.planChange(upgrade(terms = terms(pricing = PricingMode.TAX_INCLUSIVE)), billed())
            }
        }
    }

    context("changes fail closed") {
        test("a period that was never billed has nothing to prorate") {
            shouldThrow<SubscriptionException.NotBilled> { SubscriptionPlanner.planChange(upgrade(), emptyList()) }
        }

        test("a voided invoice never happened, so it does not count as billed") {
            val voided = billed().map { it.copy(transaction = it.transaction.void(now)) }

            shouldThrow<SubscriptionException.NotBilled> { SubscriptionPlanner.planChange(upgrade(), voided) }
        }

        test("an item that was not billed cannot be ended") {
            val cancel = PlanChange(subscription, ChangeId("c"), terms(), april, midApril, end = setOf(addon))

            shouldThrow<SubscriptionException.NotBilled> { SubscriptionPlanner.planChange(cancel, billed()) }
                .lineId shouldBe addon
        }

        test("starting an item that is already paid for would bill it twice") {
            val twice = PlanChange(
                subscription,
                ChangeId("t"),
                terms(),
                april,
                midApril,
                start = listOf(item(plan, "50.00")),
            )

            shouldThrow<SubscriptionException.AlreadyBilled> { SubscriptionPlanner.planChange(twice, billed()) }
        }

        test("an unpaid invoice has to be committed or voided before it can be changed") {
            val items = listOf(item(plan, "20.00"))
            val unpaid = positions(quoted(terms().taxRequest(april.start, items)), items)

            shouldThrow<SubscriptionException.PendingCharge> { SubscriptionPlanner.planChange(upgrade(), unpaid) }
        }

        test("a renewal already invoiced in advance stops the change") {
            val items = listOf(item(plan, "20.00"))
            val renewal = positions(committed(terms().taxRequest(may.start, items), "may"), items, may)

            shouldThrow<SubscriptionException.BilledAhead> {
                SubscriptionPlanner.planChange(upgrade(), billed() + renewal)
            }
        }
    }

    context("billing") {
        val items = listOf(item(plan, "20.00"))

        fun request(period: ServicePeriod) =
            BillingRequest(subscription, InvoiceId("inv"), period, items, terms())

        test("a renewal for the next period is allowed, a second invoice for this one is not") {
            SubscriptionPlanner.requireUnbilled(request(may), billed())

            shouldThrow<SubscriptionException.AlreadyBilled> {
                SubscriptionPlanner.requireUnbilled(request(april), billed())
            }
        }

        test("a free trial does not block converting before it ends") {
            val trial = billed(items = listOf(item(plan, "0.00")))
            val converted = ServicePeriod(midApril, LocalDate.of(2026, 5, 16))

            SubscriptionPlanner.requireUnbilled(request(converted), trial)
        }

        test("days a change took away from a charge can be billed again, the days before it cannot") {
            val ended = billed().map { it.copy(charge = it.charge.copy(supersededOn = midApril)) }

            SubscriptionPlanner.requireUnbilled(request(ServicePeriod(midApril, april.end)), ended)
            shouldThrow<SubscriptionException.AlreadyBilled> {
                SubscriptionPlanner.requireUnbilled(request(april), ended)
            }
        }
    }

    context("address corrections") {
        val correctAddress = terms(SampleData.waOutsideCityAddress)

        fun correction(id: TransactionId) =
            AddressCorrection(subscription, ChangeId("fix"), correctAddress, id)

        test("a correction re-charges the same amounts, for the same days, as of the original tax point") {
            val positions = billed()
            val original = positions.single().transaction

            val change = SubscriptionPlanner.planCorrection(correction(original.id), positions)

            change.effectiveDate shouldBe april.start
            change.chargeService shouldBe april
            change.lines.single().credit shouldBe usd("20.00")
            val charge = checkNotNull(change.charge)
            charge.transactionDate shouldBe april.start
            charge.taxAddress shouldBe SampleData.waOutsideCityAddress
            charge.lines.single().unitPrice shouldBe usd("20.00")
        }

        test("there is nothing to correct on a fully refunded or unrelated transaction") {
            val positions = billed()
            val original = positions.single().transaction
            val refunded = original.refund(IdempotencyKey("all"), RefundRequest.Full, now)

            shouldThrow<SubscriptionException.NothingToCorrect> {
                SubscriptionPlanner.planCorrection(
                    correction(original.id),
                    positions.map { it.copy(transaction = refunded) },
                )
            }
            shouldThrow<SubscriptionException.NothingToCorrect> {
                SubscriptionPlanner.planCorrection(correction(TransactionId.random()), positions)
            }
        }
    }
})
