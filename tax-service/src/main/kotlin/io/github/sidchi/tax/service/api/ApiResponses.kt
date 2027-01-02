package io.github.sidchi.tax.service.api

import com.fasterxml.jackson.annotation.JsonInclude
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.JurisdictionTax
import io.github.sidchi.tax.domain.LineTax
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.lifecycle.TaxRefund
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.nexus.NexusDecision
import io.github.sidchi.tax.nexus.Obligation
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private fun Money.text(): String = amount.toPlainString()

/**
 * A tax transaction as the API shows it. It is a deliberate projection of [TaxTransaction]: idempotency keys,
 * fingerprints and the optimistic-lock version stay internal, and amounts are decimal strings.
 */
data class TransactionResponse(
    /** Transaction id. */
    val id: UUID,
    /** Lifecycle status. */
    val status: TransactionStatus,
    /** Provider that calculated the quote. */
    val provider: String,
    /** Tax point date. */
    val transactionDate: LocalDate,
    /** True when the tax was estimated from cached rates during a provider outage. */
    val estimated: Boolean,
    /** ISO 4217 code of every amount. */
    val currency: String,
    /** Whether the quoted prices included tax. */
    val pricingMode: PricingMode,
    /** Sum of the lines, net of tax. */
    val subtotal: String,
    /** Total quoted tax. */
    val totalTax: String,
    /** What the customer pays. */
    val grandTotal: String,
    /** Committed tax minus refunds; zero until the transaction is committed. */
    val netTax: String,
    /** Per-line results. */
    val lines: List<LineResponse>,
    /** Tax by jurisdiction and rate. */
    val jurisdictions: List<JurisdictionTaxResponse>,
    /** Credits issued so far, oldest first. */
    val refunds: List<RefundResponse>,
    /** When the quote was created. */
    val createdAt: Instant,
    /** When the transaction last changed. */
    val updatedAt: Instant,
    /** Why tax was or was not collected per jurisdiction; absent when nexus filtering is off. */
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val nexus: List<NexusDecisionResponse> = emptyList(),
) {
    /** Factories. */
    companion object {
        /** The API view of [transaction]. */
        fun of(transaction: TaxTransaction): TransactionResponse {
            val quote = transaction.quote
            return TransactionResponse(
                id = transaction.id.value,
                status = transaction.status,
                provider = transaction.providerId.value,
                transactionDate = transaction.transactionDate,
                estimated = quote.estimated,
                currency = quote.currency.currencyCode,
                pricingMode = quote.pricingMode,
                subtotal = quote.subtotal.text(),
                totalTax = quote.totalTax.text(),
                grandTotal = quote.grandTotal.text(),
                netTax = transaction.netTax.text(),
                lines = quote.lines.map(LineResponse::of),
                jurisdictions = quote.jurisdictions.map(JurisdictionTaxResponse::of),
                refunds = transaction.refunds.map(RefundResponse::of),
                createdAt = transaction.createdAt,
                updatedAt = transaction.updatedAt,
                nexus = transaction.nexus?.decisions.orEmpty().map(NexusDecisionResponse::of),
            )
        }
    }
}

/** The nexus decision for one jurisdiction the provider levied. */
data class NexusDecisionResponse(
    /** Jurisdiction identifier. */
    val code: String,
    /** Human-readable jurisdiction name. */
    val name: String,
    /** Level of government. */
    val level: JurisdictionLevel,
    /** Whether its tax is on this quote. */
    val collected: Boolean,
    /** The reason. */
    val reason: Obligation,
) {
    internal companion object {
        fun of(decision: NexusDecision) = NexusDecisionResponse(
            code = decision.jurisdiction.code,
            name = decision.jurisdiction.name,
            level = decision.jurisdiction.level,
            collected = decision.collects,
            reason = decision.obligation,
        )
    }
}

/** Tax on one line. */
data class LineResponse(
    /** The line's id from the request. */
    val id: String,
    /** Price net of tax. */
    val taxableAmount: String,
    /** Tax on the line. */
    val tax: String,
    /** Price including tax. */
    val total: String,
    /** Per-jurisdiction detail; empty when the line is exempt. */
    val jurisdictions: List<JurisdictionTaxResponse>,
) {
    internal companion object {
        fun of(line: LineTax) = LineResponse(
            id = line.lineId.value,
            taxableAmount = line.taxableAmount.text(),
            tax = line.tax.text(),
            total = line.total.text(),
            jurisdictions = line.jurisdictions.map(JurisdictionTaxResponse::of),
        )
    }
}

/** Tax owed to one jurisdiction at one rate. */
data class JurisdictionTaxResponse(
    /** Jurisdiction identifier. */
    val code: String,
    /** Human-readable jurisdiction name. */
    val name: String,
    /** Level of government. */
    val level: JurisdictionLevel,
    /** Rate in percent, e.g. `6.5`. */
    val ratePercent: String,
    /** Amount the rate was applied to. */
    val taxableAmount: String,
    /** Tax owed. */
    val tax: String,
) {
    internal companion object {
        fun of(tax: JurisdictionTax) = JurisdictionTaxResponse(
            code = tax.levy.jurisdiction.code,
            name = tax.levy.jurisdiction.name,
            level = tax.levy.jurisdiction.level,
            ratePercent = tax.levy.rate.percent.toPlainString(),
            taxableAmount = tax.taxableAmount.text(),
            tax = tax.tax.text(),
        )
    }
}

/** One credit issued against a transaction. */
data class RefundResponse(
    /** 1 for the first refund, 2 for the second, and so on. */
    val sequence: Int,
    /** Net-of-tax amount credited. */
    val subtotal: String,
    /** Tax credited. */
    val totalTax: String,
    /** Per-line credits. */
    val lines: List<LineResponse>,
    /** When the refund was issued. */
    val createdAt: Instant,
) {
    internal companion object {
        fun of(refund: TaxRefund): RefundResponse {
            val credit: TaxQuote = refund.credit
            return RefundResponse(
                sequence = refund.sequence,
                subtotal = credit.subtotal.text(),
                totalTax = credit.totalTax.text(),
                lines = credit.lines.map(LineResponse::of),
                createdAt = refund.createdAt,
            )
        }
    }
}
