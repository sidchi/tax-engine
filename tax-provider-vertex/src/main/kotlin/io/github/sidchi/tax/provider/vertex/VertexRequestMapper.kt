package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.vertex.wire.CurrencyRef
import io.github.sidchi.tax.provider.vertex.wire.Customer
import io.github.sidchi.tax.provider.vertex.wire.LineItem
import io.github.sidchi.tax.provider.vertex.wire.Product
import io.github.sidchi.tax.provider.vertex.wire.Quantity
import io.github.sidchi.tax.provider.vertex.wire.SaleMessageType
import io.github.sidchi.tax.provider.vertex.wire.Seller
import io.github.sidchi.tax.provider.vertex.wire.SupplyRequest
import io.github.sidchi.tax.provider.vertex.wire.WireAddress

/**
 * Maps a [TaxRequest] to the provider's [SupplyRequest].
 *
 * Line amounts are sent already discounted and rounded to the currency's minor unit with the request's rounding
 * mode, exactly as [io.github.sidchi.tax.calculation.QuoteCalculator] rounds them, so the provider taxes the same
 * amount the engine prints on the invoice line. Lines are numbered 1..n in request order; results are matched back
 * on that number.
 */
internal class VertexRequestMapper(private val config: VertexConfig) {
    fun toSupplyRequest(
        request: TaxRequest,
        type: SaleMessageType,
        documentNumber: String? = null,
        chargedTax: Map<LineId, Money> = emptyMap(),
    ): SupplyRequest {
        val mapping = config.productClasses
        val productClasses = request.lines.map { it.taxCode }.associateWith { mapping.productClassFor(it) }
        val unmapped = productClasses.filterValues { it == null }.keys
        if (unmapped.isNotEmpty()) {
            throw TaxProviderException.Rejected(config.providerId, "no product class is mapped for tax codes $unmapped")
        }
        val mode = request.rounding.mode
        return SupplyRequest(
            saleMessageType = type,
            transactionType = TRANSACTION_TYPE_SALE,
            documentNumber = documentNumber,
            documentDate = request.transactionDate.toString(),
            currency = CurrencyRef(request.currency.currencyCode),
            seller = Seller(config.companyCode),
            customer = Customer(
                destination = request.shipTo?.toWire(),
                administrativeDestination = request.billTo?.toWire(),
            ),
            lineItems = request.lines.mapIndexed { index, line ->
                LineItem(
                    lineItemNumber = index + 1,
                    lineItemId = line.id.value,
                    product = Product(
                        productClass = checkNotNull(productClasses[line.taxCode]),
                        value = line.taxCode.value,
                    ),
                    quantity = Quantity(line.quantity),
                    unitPrice = line.unitPrice.amount,
                    extendedPrice = line.netAmount.rounded(mode).amount,
                    taxIncludedIndicator = request.pricingMode == PricingMode.TAX_INCLUSIVE,
                    inputTotalTax = chargedTax[line.id]?.amount,
                )
            },
        )
    }

    private fun Address.toWire() = WireAddress(
        streetAddress1 = line1,
        streetAddress2 = line2,
        city = city,
        mainDivision = region,
        postalCode = postalCode,
        country = country.value,
    )

    private companion object {
        const val TRANSACTION_TYPE_SALE = "SALE"
    }
}
