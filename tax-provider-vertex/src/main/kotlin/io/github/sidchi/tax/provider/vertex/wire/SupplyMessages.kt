package io.github.sidchi.tax.provider.vertex.wire

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigDecimal

// The JSON wire model of a Vertex O Series-style REST API, modeled on the concepts in the public documentation
// (sale message types, seller/customer, destination vs. administrative destination, line items, per-jurisdiction
// tax detail). Only the fields this adapter reads or writes are modeled, and unknown response fields are ignored,
// so the provider can add fields without breaking us. Nothing here is copied from a vendor SDK.

/** What the provider should do with a supply. */
internal enum class SaleMessageType {
    /** Calculate tax only; nothing is recorded by the provider. */
    QUOTATION,

    /** Calculate tax and record it in the provider's tax journal, the basis for returns. */
    INVOICE,

    /** The caller already charged a tax amount per line; the provider splits it across jurisdictions and records it. */
    DISTRIBUTE_TAX,
}

/** A sale to calculate tax for. */
@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class SupplyRequest(
    val saleMessageType: SaleMessageType,
    val transactionType: String,
    val documentNumber: String?,
    /** ISO-8601 date of the tax point. */
    val documentDate: String,
    val currency: CurrencyRef,
    val seller: Seller,
    val customer: Customer,
    val lineItems: List<LineItem>,
)

internal data class CurrencyRef(val isoCurrencyCodeAlpha: String)

internal data class Seller(val company: String)

/** [destination] is where the supply is delivered (ship-to); [administrativeDestination] is the bill-to address. */
@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class Customer(
    val destination: WireAddress?,
    val administrativeDestination: WireAddress?,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class WireAddress(
    val streetAddress1: String,
    val streetAddress2: String?,
    val city: String,
    /** State, province or region. */
    val mainDivision: String?,
    val postalCode: String?,
    /** ISO 3166-1 alpha-2. */
    val country: String,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class LineItem(
    /** 1-based position in the request; the key results are matched back on. */
    val lineItemNumber: Int,
    /** The caller's line id, echoed back. */
    val lineItemId: String,
    val product: Product,
    val quantity: Quantity,
    val unitPrice: BigDecimal,
    /** Line amount after discounts, at currency precision: what tax is calculated on. */
    val extendedPrice: BigDecimal,
    /** True when [extendedPrice] already includes tax. */
    val taxIncludedIndicator: Boolean,
    /** For [SaleMessageType.DISTRIBUTE_TAX] only: the tax already charged on the line. */
    val inputTotalTax: BigDecimal?,
)

/** [productClass] is the provider's taxability class; [value] is the seller's own product code. */
internal data class Product(val productClass: String, val value: String)

internal data class Quantity(val value: BigDecimal)

/** The provider's answer to a [SupplyRequest]. */
internal data class SupplyResponse(val data: SupplyResult)

internal data class SupplyResult(
    val lineItems: List<LineItemResult>,
    val totalTax: BigDecimal,
)

internal data class LineItemResult(
    val lineItemNumber: Int,
    val lineItemId: String?,
    val totalTax: BigDecimal,
    val taxes: List<TaxDetail> = emptyList(),
)

/** Tax owed to one jurisdiction for one imposition on one line. */
internal data class TaxDetail(
    val taxResult: TaxResult,
    val jurisdiction: JurisdictionRef,
    /** The rate as a fraction, e.g. `0.065`. */
    val effectiveRate: BigDecimal,
    val calculatedTax: BigDecimal,
)

/** Whether a jurisdiction taxes a line. */
internal enum class TaxResult {
    TAXABLE,
    EXEMPT,
    NONTAXABLE,

    /** Any value this adapter does not know; the response is then rejected rather than guessed at. */
    @JsonEnumDefaultValue
    UNRECOGNIZED,
}

internal data class JurisdictionRef(
    /** E.g. `STATE`, `COUNTY`, `CITY`, `COUNTRY` or a district type. */
    val jurisdictionType: String,
    val jurisdictionId: Long,
    /** The jurisdiction's name. */
    val value: String,
)

/** The body of a 4xx response. Only the machine-readable codes are read: details can echo the customer's address. */
internal data class ErrorResponse(val errors: List<ErrorDetail> = emptyList())

internal data class ErrorDetail(val code: String? = null)

/** An OAuth 2.0 client-credentials token response (RFC 6749, section 5.1). */
internal data class TokenResponse(
    @JsonProperty("access_token") val accessToken: String,
    @JsonProperty("expires_in") val expiresIn: Long,
)
