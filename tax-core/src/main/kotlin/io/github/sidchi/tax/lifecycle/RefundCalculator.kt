package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.domain.JurisdictionRate
import io.github.sidchi.tax.domain.JurisdictionTax
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.LineTax
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.sum

/**
 * Works out the tax to credit for a refund, from the committed quote and the refunds already issued.
 *
 * The rule that keeps refunds exact is **cumulative rounding**: after this refund, the total credited on a line in
 * a jurisdiction is `round(original tax × cumulative refunded / line amount)`, and this refund credits the
 * difference from what was credited before. Rounding error therefore never accumulates across refunds, the tax
 * credited never exceeds the tax charged, and the refund that brings a line to zero credits exactly the remainder,
 * whatever order or size the earlier refunds had. Rounding a fresh proportion per refund instead would let three
 * one-third refunds of a 0.10 tax credit 0.03 + 0.03 + 0.03 and leave a cent behind forever.
 *
 * The original rates, rounding mode and pricing mode are always used; today's rates are irrelevant to a refund.
 */
internal object RefundCalculator {
    /** The credit for [request] against [transaction], as a quote of positive amounts to reverse. */
    fun credit(transaction: TaxTransaction, request: RefundRequest): TaxQuote {
        val quote = transaction.quote
        val ledger = Ledger(transaction)
        val amounts: Map<LineId, Money> = when (request) {
            RefundRequest.Full ->
                quote.lines
                    .associate { it.lineId to ledger.remaining(it) }
                    .filterValues { !it.isZero }
            is RefundRequest.Lines -> request.lines.associate { it.lineId to it.amount }
        }
        validate(transaction, amounts, ledger)
        val lines = quote.lines
            .filter { it.lineId in amounts }
            .map { creditLine(it, amounts.getValue(it.lineId), ledger, quote) }
        // A credit against an estimated quote reverses estimated tax, so it is just as unconfirmed.
        return TaxQuote.fromLines(quote.currency, quote.pricingMode, quote.rounding, lines, quote.estimated)
    }

    private fun validate(transaction: TaxTransaction, amounts: Map<LineId, Money>, ledger: Ledger) {
        if (amounts.isEmpty()) {
            throw LifecycleException.InvalidRefund(transaction.id, null, "nothing is left to refund")
        }
        amounts.firstNotNullOfOrNull { (lineId, amount) ->
            problem(transaction.quote, lineId, amount, ledger)?.let { lineId to it }
        }?.let { (lineId, reason) -> throw LifecycleException.InvalidRefund(transaction.id, lineId, reason) }
    }

    private fun problem(quote: TaxQuote, lineId: LineId, amount: Money, ledger: Ledger): String? {
        val line = quote.line(lineId)
        return when {
            line == null -> "the transaction has no such line"
            amount.currency != quote.currency -> "amount is in ${amount.currency}, the transaction in ${quote.currency}"
            amount > ledger.remaining(line) -> "$amount exceeds the ${ledger.remaining(line)} still refundable"
            else -> null
        }
    }

    private fun creditLine(original: LineTax, amount: Money, ledger: Ledger, quote: TaxQuote): LineTax {
        val base = ledger.base(original)
        val cumulative = ledger.refunded(original.lineId) + amount
        val mode = quote.rounding.mode
        val taxes = original.jurisdictions.map { levy ->
            val creditedBefore = ledger.creditedTax(original.lineId, levy.levy)
            val creditedAfter = if (cumulative == base) {
                levy.tax
            } else {
                Money(
                    levy.tax.amount.multiply(cumulative.amount).divide(base.amount, levy.tax.minorUnits, mode),
                    levy.tax.currency,
                )
            }
            val credit = creditedAfter - creditedBefore
            check(!credit.isNegative && creditedAfter <= levy.tax) {
                "Cumulative refund tax for line ${original.lineId} left the range [0, ${levy.tax}]: $creditedAfter"
            }
            levy.levy to credit
        }
        val taxable = when (quote.pricingMode) {
            PricingMode.TAX_EXCLUSIVE -> amount
            PricingMode.TAX_INCLUSIVE -> amount - taxes.map { it.second }.sum(amount.currency)
        }
        check(!taxable.isNegative) { "Refund on line ${original.lineId} credits more tax than its amount" }
        return LineTax(original.lineId, taxable, taxes.map { (levy, tax) -> JurisdictionTax(levy, taxable, tax) })
    }

    /** What has been credited so far, per line and per line-and-levy, across every earlier refund. */
    private class Ledger(transaction: TaxTransaction) {
        private val pricing = transaction.quote.pricingMode
        private val currency = transaction.quote.currency
        private val credits: List<LineTax> = transaction.refunds.flatMap { it.credit.lines }

        /** The line amount refunds are measured against, in the terms the line was priced in. */
        fun base(line: LineTax): Money = when (pricing) {
            PricingMode.TAX_EXCLUSIVE -> line.taxableAmount
            PricingMode.TAX_INCLUSIVE -> line.total
        }

        fun refunded(lineId: LineId): Money = credits.filter { it.lineId == lineId }.map(::base).sum(currency)

        fun remaining(line: LineTax): Money = base(line) - refunded(line.lineId)

        fun creditedTax(lineId: LineId, levy: JurisdictionRate): Money = credits
            .filter { it.lineId == lineId }
            .flatMap { it.jurisdictions }
            .filter { it.levy == levy }
            .map { it.tax }
            .sum(currency)
    }
}
