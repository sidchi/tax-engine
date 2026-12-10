package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import java.time.LocalDate

/**
 * Which transaction line paid for which item and which days. This is the only subscription state the engine keeps,
 * and it is what lets a change months later credit the right tax at the rate that was actually charged.
 */
public data class SubscriptionCharge(
    /** The subscription. */
    public val subscriptionId: SubscriptionId,
    /** The tax transaction that charged it. */
    public val transactionId: TransactionId,
    /** The item, which is also the line id within the transaction. */
    public val lineId: LineId,
    /** What was sold, needed to charge it again after an address correction. */
    public val taxCode: ProductTaxCode,
    /** The line's price in the terms it was priced in: pre-tax, or tax-inclusive. */
    public val amount: Money,
    /** The days the line was charged for. */
    public val service: ServicePeriod,
    /** From this day on the charge was replaced by a committed change; null while it still stands. */
    public val supersededOn: LocalDate? = null,
) {
    /** True when this charge still pays for at least one day of [period]. */
    public fun paysFor(period: ServicePeriod): Boolean {
        val until = supersededOn ?: service.end
        return until > service.start && period.overlaps(ServicePeriod(service.start, until))
    }

    /** Factories. */
    public companion object {
        /** The charges [transaction] makes for [items] over [service]. */
        public fun of(
            subscriptionId: SubscriptionId,
            transaction: TaxTransaction,
            items: List<TaxableLine>,
            service: ServicePeriod,
        ): List<SubscriptionCharge> = items.map { item ->
            val line = checkNotNull(transaction.quote.line(item.id)) {
                "Transaction ${transaction.id} lacks ${item.id}"
            }
            val amount = when (transaction.quote.pricingMode) {
                PricingMode.TAX_EXCLUSIVE -> line.taxableAmount
                PricingMode.TAX_INCLUSIVE -> line.total
            }
            SubscriptionCharge(subscriptionId, transaction.id, item.id, item.taxCode, amount, service)
        }
    }
}

/** A [SubscriptionCharge] together with the current state of the transaction that made it. */
public data class ChargePosition(
    /** The charge. */
    public val charge: SubscriptionCharge,
    /** Its transaction as it is now. */
    public val transaction: TaxTransaction,
) {
    init {
        require(charge.transactionId == transaction.id) { "Charge and transaction ids differ" }
    }

    /** False once the transaction is voided: that sale never happened. */
    public val isLive: Boolean get() = transaction.status != TransactionStatus.VOIDED

    /** True while the charge stands: live and not replaced by a committed change. */
    public val isOpen: Boolean get() = isLive && charge.supersededOn == null
}
