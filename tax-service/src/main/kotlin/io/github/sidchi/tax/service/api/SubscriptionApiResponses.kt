package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.subscription.ChangeQuote
import io.github.sidchi.tax.subscription.ChangeStatus
import java.time.LocalDate
import java.util.UUID

/** A billed period and the transaction that taxes it. */
data class SubscriptionInvoiceResponse(
    /** The days billed. */
    val period: ServicePeriodBody,
    /** The tax transaction; commit or void it through `/v1/transactions`. */
    val transaction: TransactionResponse,
)

/** A mid-cycle change: what it charges, what it credits, and the difference. */
data class ChangeResponse(
    /** The billing system's subscription id. */
    val subscriptionId: String,
    /** The billing system's change id. */
    val changeId: String,
    /** Where the change is in its life. */
    val status: ChangeStatus,
    /** The day the replaced charges stop standing. */
    val effectiveDate: LocalDate,
    /** ISO 4217 code of every amount. */
    val currency: String,
    /** New charge minus credits, tax included; negative when the customer is owed money. */
    val netDue: String,
    /** The new charge, absent when the change only ends items. */
    val charge: TransactionResponse?,
    /** Credits against earlier transactions: previews until the change is committed. */
    val credits: List<CreditResponse>,
) {
    /** Factories. */
    companion object {
        /** The API view of [quote]. */
        fun of(quote: ChangeQuote) = ChangeResponse(
            subscriptionId = quote.change.subscriptionId.value,
            changeId = quote.change.changeId.value,
            status = quote.change.status,
            effectiveDate = quote.change.effectiveDate,
            currency = quote.change.currency.currencyCode,
            netDue = quote.netDue.amount.toPlainString(),
            charge = quote.charge?.let(TransactionResponse::of),
            credits = quote.credits.map { (id, credit) -> CreditResponse.of(id, credit) },
        )
    }
}

/** Tax and price credited back on one earlier transaction. */
data class CreditResponse(
    /** The transaction being credited. */
    val transactionId: UUID,
    /** Net-of-tax amount credited. */
    val subtotal: String,
    /** Tax credited. */
    val totalTax: String,
    /** Amount credited including tax. */
    val total: String,
    /** Per-line credits. */
    val lines: List<LineResponse>,
) {
    internal companion object {
        fun of(transactionId: TransactionId, credit: TaxQuote) = CreditResponse(
            transactionId = transactionId.value,
            subtotal = credit.subtotal.amount.toPlainString(),
            totalTax = credit.totalTax.amount.toPlainString(),
            total = credit.grandTotal.amount.toPlainString(),
            lines = credit.lines.map(LineResponse::of),
        )
    }
}
