package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.JurisdictionRate
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRate
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import java.time.LocalDate

/**
 * An in-process [TaxProvider] backed by a [RuleTable].
 *
 * It sources tax from the request's tax address (ship-to, else bill-to), applies every matching jurisdiction rule
 * to every line according to that line's product tax code, and hands the resulting rates to [QuoteCalculator].
 *
 * It fails closed: an address no rule covers throws [TaxProviderException.UnsupportedAddress], and a standard-rated
 * line in a jurisdiction with no rate on the transaction date throws [TaxProviderException.RateNotAvailable]. A
 * jurisdiction that genuinely taxes nothing (a state with no sales tax) is written as a rule that exempts
 * everything, so "no tax here" is always a statement in the table, never the absence of one.
 *
 * Being local and deterministic, it is the reference provider for tests and the natural last-resort fallback
 * when a remote provider is down.
 */
public class RuleTableProvider(
    private val table: RuleTable,
    override val id: ProviderId = DEFAULT_ID,
) : TaxProvider {
    override fun quote(request: TaxRequest): TaxQuote {
        val address = request.taxAddress
        val rules = table.rulesFor(address)
        if (rules.isEmpty()) {
            throw TaxProviderException.UnsupportedAddress(id, address)
        }
        val rates: Map<LineId, List<JurisdictionRate>> = request.lines.associate { line ->
            line.id to rules.mapNotNull { rule -> levy(rule, line.taxCode, request.transactionDate) }
        }
        return QuoteCalculator.calculate(request, rates)
    }

    /** The rate [rule] levies on products with [code] on [date], or null when the product is exempt there. */
    private fun levy(rule: JurisdictionRule, code: ProductTaxCode, date: LocalDate): JurisdictionRate? {
        val rate = when (val taxability = rule.taxabilityOf(code)) {
            Taxability.Standard ->
                rule.standardRateOn(date) ?: throw TaxProviderException.RateNotAvailable(id, rule.jurisdiction, date)
            is Taxability.Reduced -> taxability.rate
            Taxability.ZeroRated -> TaxRate.ZERO
            Taxability.Exempt -> null
        }
        return rate?.let { JurisdictionRate(rule.jurisdiction, it) }
    }

    /** Defaults. */
    public companion object {
        /** The id used when none is given. */
        public val DEFAULT_ID: ProviderId = ProviderId("rule-table")
    }
}
