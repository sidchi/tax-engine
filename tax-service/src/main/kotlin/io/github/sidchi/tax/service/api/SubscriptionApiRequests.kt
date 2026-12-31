package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.subscription.AddressCorrection
import io.github.sidchi.tax.subscription.BillingCycle
import io.github.sidchi.tax.subscription.BillingInterval
import io.github.sidchi.tax.subscription.BillingRequest
import io.github.sidchi.tax.subscription.ChangeId
import io.github.sidchi.tax.subscription.InvoiceId
import io.github.sidchi.tax.subscription.PlanChange
import io.github.sidchi.tax.subscription.ServicePeriod
import io.github.sidchi.tax.subscription.SubscriptionId
import io.github.sidchi.tax.subscription.SubscriptionTerms
import java.time.LocalDate
import java.util.UUID

// Everything that can be checked without the ledger is checked here, inside `validated`. The services build tax
// requests from these objects later, where a failed `require` would surface as a 500 instead of a 400.

/** How the subscription is taxed right now; the billing system sends it with every event. */
data class SubscriptionTermsBody(
    /** ISO 4217 code every item is priced in. */
    val currency: String,
    /** Where the service is consumed; sources tax when present. */
    val shipTo: AddressBody? = null,
    /** Billing address; sources tax when there is no [shipTo]. */
    val billTo: AddressBody? = null,
    /** Whether prices include tax. */
    val pricingMode: PricingMode = PricingMode.TAX_EXCLUSIVE,
    /** How tax is rounded; per line, half-up when omitted. */
    val rounding: RoundingBody = RoundingBody(),
) {
    internal fun toDomain(): SubscriptionTerms {
        require(shipTo != null || billTo != null) { "Subscription terms need a shipTo or a billTo address" }
        return SubscriptionTerms(
            currency = currencyOf(currency),
            shipTo = shipTo?.toDomain(),
            billTo = billTo?.toDomain(),
            pricingMode = pricingMode,
            rounding = RoundingPolicy(rounding.level, rounding.mode),
        )
    }
}

/** Days of service, from [start] (inclusive) to [end] (exclusive). */
data class ServicePeriodBody(
    /** First day of service. */
    val start: LocalDate,
    /** The day after the last day of service. */
    val end: LocalDate,
) {
    internal fun toDomain() = ServicePeriod(start, end)

    internal companion object {
        fun of(period: ServicePeriod) = ServicePeriodBody(period.start, period.end)
    }
}

private fun List<LineBody>.toItems(terms: SubscriptionTerms): List<TaxableLine> {
    require(size <= MAX_LINES) { "A subscription event can have at most $MAX_LINES items" }
    return map { it.toDomain(terms.currency) }
}

/** `POST /v1/subscriptions/{id}/invoices`: a first invoice or a renewal for one service period. */
data class InvoiceBody(
    /** The days the invoice pays for. */
    val period: ServicePeriodBody,
    /** The subscription's items, priced for the whole period. Item ids must be stable across invoices. */
    val items: List<LineBody>,
    /** Terms at the time of billing. */
    val terms: SubscriptionTermsBody,
    /** The date whose rates apply; the start of the period when omitted. */
    val taxPoint: LocalDate? = null,
) {
    /** The domain request this body describes. */
    fun toDomain(subscriptionId: SubscriptionId, invoiceId: InvoiceId): BillingRequest = validated {
        val domainTerms = terms.toDomain()
        val servicePeriod = period.toDomain()
        BillingRequest(
            subscriptionId = subscriptionId,
            invoiceId = invoiceId,
            period = servicePeriod,
            items = items.toItems(domainTerms),
            terms = domainTerms,
            taxPoint = taxPoint ?: servicePeriod.start,
        ).also { it.toTaxRequest() }
    }
}

/**
 * `POST /v1/subscriptions/{id}/trial-conversion`: the first paid period after a trial. The billing cycle is anchored
 * on [conversionDate], so the caller does not work out the period (or its month-end rules) itself.
 */
data class TrialConversionBody(
    /** The day the subscription starts paying. */
    val conversionDate: LocalDate,
    /** Length of each paid period. */
    val interval: BillingInterval,
    /** The paid items, priced for a whole period. */
    val items: List<LineBody>,
    /** Terms on the conversion date. */
    val terms: SubscriptionTermsBody,
) {
    /** The invoice for period 0 of the cycle anchored on [conversionDate]. */
    fun toDomain(subscriptionId: SubscriptionId, invoiceId: InvoiceId): BillingRequest {
        val first = validated { BillingCycle(conversionDate, interval).period(0) }
        return InvoiceBody(ServicePeriodBody.of(first), items, terms).toDomain(subscriptionId, invoiceId)
    }
}

/** `POST /v1/subscriptions/{id}/changes`: an upgrade, downgrade, seat change, add-on or cancellation. */
data class PlanChangeBody(
    /** The current billing period. */
    val period: ServicePeriodBody,
    /** The day the change takes effect. */
    val effectiveDate: LocalDate,
    /** Terms for the new charge. */
    val terms: SubscriptionTermsBody,
    /** Ids of the items that stop. */
    val end: List<String> = emptyList(),
    /** Items that start, priced for a whole period; the engine prorates them. */
    val start: List<LineBody> = emptyList(),
) {
    /** The domain request this body describes. */
    fun toDomain(subscriptionId: SubscriptionId, changeId: ChangeId): PlanChange = validated {
        require(end.size <= MAX_LINES) { "A change can end at most $MAX_LINES items" }
        val domainTerms = terms.toDomain()
        PlanChange(
            subscriptionId = subscriptionId,
            changeId = changeId,
            terms = domainTerms,
            period = period.toDomain(),
            effectiveDate = effectiveDate,
            end = end.map(::LineId).toSet(),
            start = start.toItems(domainTerms),
        )
    }
}

/** `POST /v1/subscriptions/{id}/address-corrections`: an invoice was taxed at an address that was wrong then. */
data class AddressCorrectionBody(
    /** The committed transaction that was sourced to the wrong address. */
    val transactionId: UUID,
    /** Terms with the address that should have been used. */
    val terms: SubscriptionTermsBody,
) {
    /** The domain request this body describes. */
    fun toDomain(subscriptionId: SubscriptionId, changeId: ChangeId): AddressCorrection = validated {
        AddressCorrection(subscriptionId, changeId, terms.toDomain(), TransactionId(transactionId))
    }
}
