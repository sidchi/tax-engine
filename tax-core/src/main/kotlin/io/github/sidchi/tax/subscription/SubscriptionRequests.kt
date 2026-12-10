package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.TransactionId
import java.time.LocalDate
import java.util.Currency

/**
 * How a subscription is taxed *right now*: its currency, pricing and rounding, and where the customer is.
 *
 * The billing system owns the subscription and sends the current terms with every event. The engine never stores the
 * addresses, so a customer who moves needs no special call: the next invoice or change simply carries the new one,
 * while tax already charged stays with the jurisdiction it was charged for.
 */
public data class SubscriptionTerms(
    /** Invoice currency. */
    public val currency: Currency,
    /** Where the service is consumed, when known. */
    public val shipTo: Address?,
    /** The billing address, when known. */
    public val billTo: Address?,
    /** Whether prices include tax. */
    public val pricingMode: PricingMode = PricingMode.TAX_EXCLUSIVE,
    /** How tax is rounded. */
    public val rounding: RoundingPolicy = RoundingPolicy.DEFAULT,
) {
    /** A tax request for [lines] under these terms, with the tax point on [date]. */
    public fun taxRequest(date: LocalDate, lines: List<TaxableLine>): TaxRequest =
        TaxRequest(currency, date, lines, shipTo, billTo, pricingMode, rounding)
}

/**
 * One regular invoice: a new subscription's first period, a renewal, or the first paid period after a trial.
 *
 * Line ids are the subscription's item ids and must stay the same from invoice to invoice, because that is how a
 * later change finds what was charged for an item. Prices are for the whole [period].
 */
public data class BillingRequest(
    /** The subscription being billed. */
    public val subscriptionId: SubscriptionId,
    /** The billing system's invoice id; makes the call safe to retry. */
    public val invoiceId: InvoiceId,
    /** The service the invoice pays for. */
    public val period: ServicePeriod,
    /** The subscription's items; a free trial is billed (if at all) with zero prices. */
    public val items: List<TaxableLine>,
    /** Terms at the time of billing. */
    public val terms: SubscriptionTerms,
    /** The date whose rates apply; the start of the period unless the invoice is dated otherwise. */
    public val taxPoint: LocalDate = period.start,
) {
    /** The tax request for this invoice. */
    public fun toTaxRequest(): TaxRequest = terms.taxRequest(taxPoint, items)

    /** The key the invoice's tax transaction is quoted under. */
    public val idempotencyKey: IdempotencyKey
        get() = IdempotencyKey("sub:$subscriptionId:invoice:$invoiceId")
}

/** Something that alters what has already been billed, and therefore may need credits as well as a new charge. */
public sealed interface ChangeRequest {
    /** The subscription being changed. */
    public val subscriptionId: SubscriptionId

    /** The billing system's id for this change; makes the call safe to retry. */
    public val changeId: ChangeId

    /** Terms for the new charge. */
    public val terms: SubscriptionTerms

    /** The key the change's new charge is quoted under. */
    public val chargeKey: IdempotencyKey
        get() = IdempotencyKey("sub:$subscriptionId:change:$changeId")
}

/**
 * A mid-cycle change of items: an upgrade or downgrade, a seat count change, an add-on, or a cancellation.
 *
 * The unused part of every item in [end] is credited from what was charged for it, and every item in [start] is
 * charged for the rest of the [period]. An item whose price or quantity changes appears in both.
 */
public data class PlanChange(
    override val subscriptionId: SubscriptionId,
    override val changeId: ChangeId,
    override val terms: SubscriptionTerms,
    /** The current billing period. */
    public val period: ServicePeriod,
    /** The day the change takes effect; it counts as used under the new items. */
    public val effectiveDate: LocalDate,
    /** Items that stop. */
    public val end: Set<LineId> = emptySet(),
    /** Items that start, priced for a whole period; the engine prorates them. */
    public val start: List<TaxableLine> = emptyList(),
) : ChangeRequest {
    init {
        require(effectiveDate in period) {
            "Effective date $effectiveDate is outside the period ${period.start} to ${period.end}"
        }
        require(end.isNotEmpty() || start.isNotEmpty()) { "A plan change must end or start at least one item" }
        require(start.map { it.id }.toSet().size == start.size) { "Each started item may appear only once" }
    }
}

/**
 * The address an invoice was taxed at was *wrong when it was billed*, as opposed to the customer having moved since.
 *
 * The invoice's unrefunded amounts are credited and charged again at the corrected address in [terms], with the
 * original tax point, so the rates are the ones that should have applied then.
 */
public data class AddressCorrection(
    override val subscriptionId: SubscriptionId,
    override val changeId: ChangeId,
    override val terms: SubscriptionTerms,
    /** The committed transaction that was sourced to the wrong address. */
    public val transactionId: TransactionId,
) : ChangeRequest
