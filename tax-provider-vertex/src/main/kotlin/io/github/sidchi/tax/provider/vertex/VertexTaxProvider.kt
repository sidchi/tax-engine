package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.vertex.wire.SaleMessageType
import java.time.Clock

/**
 * A [TaxProvider] backed by a Vertex O Series-style REST API, modeled on the public documentation's concepts and
 * verified against a local WireMock stub. It never needs real credentials to build or test.
 *
 * Three calls, matching the provider's sale message types:
 * - [quote] (quotation): calculate only; the provider records nothing. This is the [TaxProvider] SPI.
 * - [invoice]: calculate and record the tax in the provider's journal, the basis for the filed return. Not
 *   side-effect free: invoicing the same document twice records it twice, so each document number must be
 *   invoiced once; the transaction lifecycle owns that guarantee.
 * - [distributeTax]: the caller has already charged a tax amount per line (e.g. a legacy or marketplace checkout)
 *   and the provider splits it across jurisdictions and records it.
 *
 * For [quote] and [invoice] the provider decides *which* jurisdictions and rates apply, and the cents come from
 * [QuoteCalculator], like every other provider, so rounding is identical whichever provider answered. The
 * provider's own per-line totals are then cross-checked against the recalculation (within one minor unit per
 * jurisdiction), so a provider whose reported rates disagree with what it charged fails loudly instead of producing
 * an invoice nobody can reconcile.
 *
 * Failures are [io.github.sidchi.tax.provider.TaxProviderException]s: `Unavailable` (timeouts, throttling, 5xx,
 * authentication), `Rejected` (4xx, unmapped product codes) and `InvalidResponse` (anything unparseable or
 * inconsistent). Retries beyond one token refresh, backoff and circuit breaking are deliberately left to the
 * resilience layer that wraps every provider.
 */
public class VertexTaxProvider internal constructor(
    private val config: VertexConfig,
    private val supplies: SuppliesClient,
) : TaxProvider {
    /** A provider for [config]; [clock] drives access-token expiry and is injectable for tests. */
    public constructor(config: VertexConfig, clock: Clock = Clock.systemUTC()) :
        this(config, SuppliesClient.create(config, clock))

    private val requests = VertexRequestMapper(config)
    private val responses = VertexResponseMapper(config.providerId)

    override val id: ProviderId get() = config.providerId

    override fun quote(request: TaxRequest): TaxQuote = calculate(request, SaleMessageType.QUOTATION, null)

    /**
     * Calculates tax for [request] and records it with the provider under [documentNumber], the invoice number.
     *
     * @throws io.github.sidchi.tax.provider.TaxProviderException if the provider cannot calculate or record it.
     */
    public fun invoice(request: TaxRequest, documentNumber: String): TaxQuote =
        calculate(request, SaleMessageType.INVOICE, validDocumentNumber(documentNumber))

    /**
     * Has the provider split [chargedTax], the tax already charged on each line of [request], across jurisdictions,
     * and records it under [documentNumber].
     *
     * The returned quote carries the provider's split as-is: line tax equals [chargedTax] exactly, and the
     * jurisdiction detail adds up to it. [chargedTax] needs an entry for every line, in the request currency, in
     * whole minor units and not negative.
     *
     * @throws io.github.sidchi.tax.provider.TaxProviderException if the provider cannot split or record it.
     */
    public fun distributeTax(request: TaxRequest, documentNumber: String, chargedTax: Map<LineId, Money>): TaxQuote {
        val lineIds = request.lines.map { it.id }.toSet()
        require(chargedTax.keys == lineIds) {
            "Charged tax must cover exactly the request's lines; missing ${lineIds - chargedTax.keys}, " +
                "unknown ${chargedTax.keys - lineIds}"
        }
        chargedTax.forEach { (lineId, tax) ->
            require(tax.currency == request.currency && !tax.isNegative && tax.isWholeMinorUnits()) {
                "Charged tax on line $lineId must be a non-negative ${request.currency} amount in whole minor " +
                    "units, but was $tax"
            }
        }
        val body = requests.toSupplyRequest(
            request,
            SaleMessageType.DISTRIBUTE_TAX,
            validDocumentNumber(documentNumber),
            chargedTax,
        )
        val results = responses.resultsByLine(request, supplies.post(body))
        return responses.distributed(request, results, chargedTax)
    }

    private fun calculate(request: TaxRequest, type: SaleMessageType, documentNumber: String?): TaxQuote {
        val body = requests.toSupplyRequest(request, type, documentNumber)
        val results = responses.resultsByLine(request, supplies.post(body))
        val quote = QuoteCalculator.calculate(request, responses.rates(request, results))
        responses.verify(quote, results)
        return quote
    }

    private fun validDocumentNumber(documentNumber: String): String {
        require(documentNumber.isNotBlank() && documentNumber.length <= MAX_DOCUMENT_NUMBER_LENGTH) {
            "Document number must be non-blank and at most $MAX_DOCUMENT_NUMBER_LENGTH characters"
        }
        return documentNumber
    }

    /** Limits. */
    public companion object {
        /** Longest accepted document (invoice) number. */
        public const val MAX_DOCUMENT_NUMBER_LENGTH: Int = 50
    }
}
