package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.TransactionStatus

/**
 * The subscription rules, as pure functions of what was charged before:
 *
 * - **Credits reverse, charges calculate.** The unused part of an old item is refunded from its committed transaction,
 *   at the rates and jurisdictions charged then. The new item is quoted on the effective date, at today's rates and
 *   the customer's current address. An upgrade after a move therefore credits one state and charges another.
 * - **Proration is by day** (see [ServicePeriod.prorateFrom]), measured against the days the old charge paid for,
 *   so a second change in the same period prorates the first change's charge correctly.
 * - **Nothing is guessed.** Unpaid, missing or later charges stop the change with a [SubscriptionException].
 */
public object SubscriptionPlanner {
    /** Refuses [request] if any of its items is already charged for some of the same days. */
    public fun requireUnbilled(request: BillingRequest, positions: List<ChargePosition>) {
        val items = request.items.map { it.id }.toSet()
        // Zero-price charges (a free trial) never block: converting early bills days the trial "covered".
        val clash = positions.firstOrNull {
            it.isLive && it.charge.lineId in items && !it.charge.amount.isZero && it.charge.paysFor(request.period)
        }
        if (clash != null) {
            throw SubscriptionException.AlreadyBilled(
                request.subscriptionId,
                clash.charge.lineId,
                clash.transaction.id,
            )
        }
    }

    /** Plans a mid-cycle change; [positions] are the subscription's charges that run past the effective date. */
    public fun planChange(change: PlanChange, positions: List<ChargePosition>): ChangePlan {
        val date = change.effectiveDate
        if (positions.none { it.isLive && date in it.charge.service }) {
            throw SubscriptionException.NotBilled(change.subscriptionId, null)
        }
        val open = positions.filter { it.isOpen && it.charge.service.end > date }
        requireSettled(open)
        val affected = change.end + change.start.map { it.id }
        requireNothingAhead(change, open, affected)

        val replaced = open.filter { date in it.charge.service && it.charge.lineId in affected }
        requireItemsMatch(change, replaced)
        replaced.forEach { requireSameTerms(it, change.terms) }
        replaced.firstOrNull { it.charge.service.end != change.period.end }?.let {
            throw SubscriptionException.Mismatch(
                it.transaction.id,
                "it bills up to ${it.charge.service.end}, but the change's period ends on ${change.period.end}",
            )
        }

        val mode = change.terms.rounding.mode
        val lines = replaced.map {
            val unused = it.charge.service.prorateFrom(date, it.charge.amount, mode)
            changeLine(it, minOf(unused, refundable(it)))
        }
        val started = change.start.map {
            val price = change.period.prorateFrom(date, it.netAmount.rounded(mode), mode)
            TaxableLine(it.id, it.taxCode, price)
        }
        return ChangePlan(
            effectiveDate = date,
            lines = lines,
            charge = started.takeIf { it.isNotEmpty() }?.let { change.terms.taxRequest(date, it) },
            chargeService = ServicePeriod(date, change.period.end),
        )
    }

    /** Plans an address correction; [positions] are the charges of the transaction being corrected. */
    public fun planCorrection(correction: AddressCorrection, positions: List<ChargePosition>): ChangePlan {
        val wrong = positions.filter { it.charge.transactionId == correction.transactionId && it.isOpen }
        requireSettled(wrong)
        val remaining = wrong.filter { !refundable(it).isZero }
        if (remaining.isEmpty()) {
            throw SubscriptionException.NothingToCorrect(correction.transactionId)
        }
        wrong.forEach { requireSameTerms(it, correction.terms) }

        val original = remaining.first()
        val items = remaining.map { TaxableLine(it.charge.lineId, it.charge.taxCode, refundable(it)) }
        return ChangePlan(
            effectiveDate = original.charge.service.start,
            lines = wrong.map { changeLine(it, refundable(it)) },
            charge = correction.terms.taxRequest(original.transaction.transactionDate, items),
            chargeService = original.charge.service,
        )
    }

    private fun requireSettled(positions: List<ChargePosition>) {
        positions.firstOrNull { it.transaction.status == TransactionStatus.QUOTED }
            ?.let { throw SubscriptionException.PendingCharge(it.transaction.id) }
    }

    private fun requireNothingAhead(change: PlanChange, open: List<ChargePosition>, affected: Set<LineId>) {
        open.firstOrNull {
            it.charge.lineId in affected && it.charge.service.start > change.effectiveDate && !it.charge.amount.isZero
        }?.let { throw SubscriptionException.BilledAhead(it.transaction.id) }
    }

    /** Every ended item must have a charge to credit; an item that only starts must not already be paid for. */
    private fun requireItemsMatch(change: PlanChange, replaced: List<ChargePosition>) {
        val missing = change.end - replaced.map { it.charge.lineId }.toSet()
        if (missing.isNotEmpty()) {
            throw SubscriptionException.NotBilled(change.subscriptionId, missing.first())
        }
        replaced.firstOrNull { it.charge.lineId !in change.end && !it.charge.amount.isZero }?.let {
            throw SubscriptionException.AlreadyBilled(change.subscriptionId, it.charge.lineId, it.transaction.id)
        }
    }

    /** Credits and charges can only be netted when both are in the same currency and priced the same way. */
    private fun requireSameTerms(position: ChargePosition, terms: SubscriptionTerms) {
        val quote = position.transaction.quote
        if (quote.currency != terms.currency || quote.pricingMode != terms.pricingMode) {
            throw SubscriptionException.Mismatch(
                position.transaction.id,
                "it was billed in ${quote.currency} ${quote.pricingMode}, not ${terms.currency} ${terms.pricingMode}",
            )
        }
    }

    private fun refundable(position: ChargePosition): Money =
        checkNotNull(position.transaction.refundableAmount(position.charge.lineId))

    private fun changeLine(position: ChargePosition, credit: Money): ChangeLine =
        ChangeLine(position.transaction.id, position.charge.lineId, credit)
}
