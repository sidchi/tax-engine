package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.JurisdictionRate
import io.github.sidchi.tax.domain.JurisdictionTax
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.LineTax
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRate
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.sum
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.vertex.wire.LineItemResult
import io.github.sidchi.tax.provider.vertex.wire.SupplyResponse
import io.github.sidchi.tax.provider.vertex.wire.TaxDetail
import io.github.sidchi.tax.provider.vertex.wire.TaxResult
import java.math.BigDecimal

/**
 * Validates the provider's [SupplyResponse] against the request it answers and extracts what the engine needs.
 *
 * Every check fails with [TaxProviderException.InvalidResponse]; nothing is repaired or defaulted. In particular:
 * - every request line must come back exactly once, matched on its 1-based line number (and on the echoed line id,
 *   when the provider sends one), so a dropped line can never become an untaxed line;
 * - `EXEMPT` and `NONTAXABLE` detail is dropped (the line owes nothing there), `TAXABLE` detail at a zero rate is
 *   kept (zero-rated is reported), and any other tax result is rejected rather than guessed at;
 * - several impositions by the same jurisdiction on one line (e.g. a state's general and special sales tax) are
 *   combined into one levy with the summed rate, because the engine reports tax per jurisdiction.
 */
internal class VertexResponseMapper(private val providerId: ProviderId) {
    /** The provider's result for every request line, keyed by line id. */
    fun resultsByLine(request: TaxRequest, response: SupplyResponse): Map<LineId, LineItemResult> {
        val items = response.data.lineItems
        val numbers = items.map { it.lineItemNumber }
        ensure(numbers.sorted() == (1..request.lines.size).toList()) {
            "expected line items 1..${request.lines.size} exactly once each, but got $numbers"
        }
        return items.sortedBy { it.lineItemNumber }.associate { item ->
            val line = request.lines[item.lineItemNumber - 1]
            ensure(item.lineItemId == null || item.lineItemId == line.id.value) {
                "line item ${item.lineItemNumber} echoes id '${item.lineItemId}', but was sent as '${line.id}'"
            }
            line.id to item
        }
    }

    /** The levies the provider applied to each line, ready for [io.github.sidchi.tax.calculation.QuoteCalculator]. */
    fun rates(request: TaxRequest, results: Map<LineId, LineItemResult>): Map<LineId, List<JurisdictionRate>> =
        results.mapValues { (_, item) -> levies(request, item).map { it.rate } }

    /**
     * Checks the engine's recalculated [quote] against the tax the provider itself reported per line.
     *
     * The two may legitimately differ by rounding: at most one minor unit per jurisdiction on the line. Anything
     * more means the rates the provider reported are not the rates it charged, and neither number can be trusted.
     */
    fun verify(quote: TaxQuote, results: Map<LineId, LineItemResult>) {
        val minorUnit = BigDecimal.ONE.movePointLeft(quote.currency.defaultFractionDigits)
        quote.lines.forEach { line ->
            val reported = results.getValue(line.lineId).totalTax
            val tolerance = minorUnit * BigDecimal(line.jurisdictions.size.coerceAtLeast(1))
            ensure((reported - line.tax.amount).abs() <= tolerance) {
                "line ${line.lineId}: the provider charged ${reported.toPlainString()} " +
                    "but its own rates give ${line.tax.amount.toPlainString()}"
            }
        }
    }

    /**
     * Builds the quote for a distribute-tax call from the provider's per-jurisdiction amounts, taken as-is.
     *
     * Unlike a quotation, the tax per line is fixed by the caller ([chargedTax]); the provider only decides how it
     * splits across jurisdictions. Recalculating from rates would change the total, so instead the split must add up
     * to exactly what was charged, in whole minor units.
     */
    fun distributed(
        request: TaxRequest,
        results: Map<LineId, LineItemResult>,
        chargedTax: Map<LineId, Money>,
    ): TaxQuote {
        val currency = request.currency
        val lines = request.lines.map { line ->
            val charged = chargedTax.getValue(line.id)
            val levies = levies(request, results.getValue(line.id))
            val split = levies.map { Money(it.tax, currency) }
            ensure(split.sum(currency) == charged && split.all { it.isWholeMinorUnits() }) {
                "line ${line.id}: the provider split ${charged.amount.toPlainString()} into " +
                    "${split.map { it.amount.toPlainString() }}, which is not an exact split"
            }
            val amount = line.netAmount.rounded(request.rounding.mode)
            val taxable = if (request.pricingMode == PricingMode.TAX_INCLUSIVE) amount - charged else amount
            LineTax(line.id, taxable, levies.zip(split) { levy, tax -> JurisdictionTax(levy.rate, taxable, tax) })
        }
        val summary = lines.flatMap { it.jurisdictions }.groupBy { it.levy }.map { (levy, taxes) ->
            JurisdictionTax(levy, taxes.map { it.taxableAmount }.sum(currency), taxes.map { it.tax }.sum(currency))
        }
        return TaxQuote(currency, request.pricingMode, request.rounding, lines, summary)
    }

    /** A jurisdiction's combined rate on a line, and the tax the provider calculated for it. */
    private class Levy(val rate: JurisdictionRate, val tax: BigDecimal)

    private fun levies(request: TaxRequest, item: LineItemResult): List<Levy> {
        ensure(item.taxes.none { it.taxResult == TaxResult.UNRECOGNIZED }) {
            "line item ${item.lineItemNumber} has a tax result this adapter does not recognize"
        }
        val country = request.taxAddress.country
        return item.taxes
            .filter { it.taxResult == TaxResult.TAXABLE }
            .groupBy { jurisdictionOf(it, item, request) }
            .map { (jurisdiction, impositions) ->
                val rate = impositions.map { it.effectiveRate }.fold(BigDecimal.ZERO, BigDecimal::add)
                ensure(impositions.all { it.effectiveRate.signum() >= 0 } && rate <= BigDecimal.ONE) {
                    "line item ${item.lineItemNumber}: rate ${rate.toPlainString()} for ${jurisdiction.code} " +
                        "in $country is outside 0..1"
                }
                val tax = impositions.map { it.calculatedTax }.fold(BigDecimal.ZERO, BigDecimal::add)
                Levy(JurisdictionRate(jurisdiction, TaxRate.ofFraction(rate)), tax)
            }
    }

    private fun jurisdictionOf(detail: TaxDetail, item: LineItemResult, request: TaxRequest): Jurisdiction {
        val ref = detail.jurisdiction
        ensure(ref.value.isNotBlank()) { "line item ${item.lineItemNumber} names a jurisdiction without a name" }
        return Jurisdiction(
            country = request.taxAddress.country,
            level = levelOf(ref.jurisdictionType),
            code = ref.jurisdictionId.toString(),
            name = ref.value,
        )
    }

    private inline fun ensure(condition: Boolean, reason: () -> String) {
        if (!condition) {
            throw TaxProviderException.InvalidResponse(providerId, reason())
        }
    }

    private companion object {
        val STATE_TYPES = setOf("STATE", "PROVINCE", "TERRITORY")
        val COUNTY_TYPES = setOf("COUNTY", "PARISH", "BOROUGH")
        val CITY_TYPES = setOf("CITY", "TOWN", "TOWNSHIP", "MUNICIPALITY")

        /**
         * Maps the provider's jurisdiction type onto the engine's levels. Providers have many special-purpose types
         * (transit, stadium, improvement districts); all of them are districts to the engine.
         */
        fun levelOf(type: String): JurisdictionLevel = when (type.uppercase()) {
            "COUNTRY" -> JurisdictionLevel.COUNTRY
            in STATE_TYPES -> JurisdictionLevel.STATE
            in COUNTY_TYPES -> JurisdictionLevel.COUNTY
            in CITY_TYPES -> JurisdictionLevel.CITY
            else -> JurisdictionLevel.DISTRICT
        }
    }
}
