package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Discount
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.RoundingLevel
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.Currency

/** The request body is well-formed JSON but does not describe a valid request. Answered with 400. */
class InvalidRequestException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Runs [build], turning the domain's own validation failures into an [InvalidRequestException]. Only request
 * *construction* runs in here, so an [IllegalArgumentException] from a bug further in still surfaces as a 500.
 */
internal fun <T> validated(build: () -> T): T = try {
    build()
} catch (e: IllegalArgumentException) {
    throw InvalidRequestException(e.message ?: "Invalid request", e)
}

/**
 * Plain, bounded decimal notation. `BigDecimal` would happily parse `1e999999999` and then spend minutes and
 * gigabytes rescaling it, so exponents and very long numbers are refused before a `BigDecimal` is ever built.
 */
private val DECIMAL = Regex("""\d{1,15}(\.\d{1,9})?""")

internal const val MAX_LINES = 1_000

private fun decimal(value: String, field: String): BigDecimal {
    require(DECIMAL.matches(value)) {
        "$field must be a non-negative decimal string such as \"19.99\" (at most 15 integer and 9 fraction digits)"
    }
    return BigDecimal(value)
}

internal fun currencyOf(code: String): Currency = try {
    Currency.getInstance(code)
} catch (e: IllegalArgumentException) {
    throw InvalidRequestException("'$code' is not an ISO 4217 currency code", e)
}

/** `POST /v1/transactions`: what to quote tax for. Amounts are decimal strings, never JSON floats. */
data class QuoteRequestBody(
    /** ISO 4217 code every line is priced in. */
    val currency: String,
    /** Tax point date (ISO 8601). */
    val transactionDate: LocalDate,
    /** Invoice lines, in order. */
    val lines: List<LineBody>,
    /** Delivery address; sources tax when present. */
    val shipTo: AddressBody? = null,
    /** Billing address; sources tax when there is no [shipTo]. */
    val billTo: AddressBody? = null,
    /** Whether prices include tax. */
    val pricingMode: PricingMode = PricingMode.TAX_EXCLUSIVE,
    /** How tax is rounded; per line, half-up when omitted. */
    val rounding: RoundingBody = RoundingBody(),
) {
    /** The domain request this body describes. */
    fun toDomain(): TaxRequest = validated {
        require(lines.size <= MAX_LINES) { "A request can have at most $MAX_LINES lines" }
        val invoiceCurrency = currencyOf(currency)
        TaxRequest(
            currency = invoiceCurrency,
            transactionDate = transactionDate,
            lines = lines.map { it.toDomain(invoiceCurrency) },
            shipTo = shipTo?.toDomain(),
            billTo = billTo?.toDomain(),
            pricingMode = pricingMode,
            rounding = RoundingPolicy(rounding.level, rounding.mode),
        )
    }
}

/** One invoice line. */
data class LineBody(
    /** Unique within the request. */
    val id: String,
    /** Provider-neutral product tax code, e.g. `SAAS`. */
    val taxCode: String,
    /** Price of one unit, as a decimal string. */
    val unitPrice: String,
    /** Number of units, as a decimal string; may be fractional. */
    val quantity: String = "1",
    /** Discounts, each taken from the gross line amount. */
    val discounts: List<DiscountBody> = emptyList(),
) {
    internal fun toDomain(currency: Currency) = TaxableLine(
        id = LineId(id),
        taxCode = ProductTaxCode(taxCode),
        unitPrice = Money(decimal(unitPrice, "unitPrice"), currency),
        quantity = decimal(quantity, "quantity"),
        discounts = discounts.map { it.toDomain(currency) },
    )
}

/** How a [DiscountBody.value] is read. */
enum class DiscountType {
    /** An amount in the request currency. */
    FIXED,

    /** A fraction of the gross line amount, e.g. `0.10` for 10% off. */
    PERCENTAGE,
}

/** A price reduction applied before tax. */
data class DiscountBody(
    /** Fixed amount or fraction. */
    val type: DiscountType,
    /** The amount or fraction, as a decimal string. */
    val value: String,
) {
    internal fun toDomain(currency: Currency): Discount = when (type) {
        DiscountType.FIXED -> Discount.Fixed(Money(decimal(value, "discount value"), currency))
        DiscountType.PERCENTAGE -> Discount.Percentage(decimal(value, "discount value"))
    }
}

/** A postal address, reduced to the fields that source tax. */
data class AddressBody(
    /** First street line. */
    val line1: String,
    /** City or locality. */
    val city: String,
    /** ISO 3166-1 alpha-2 country code. */
    val country: String,
    /** State or region code; required for the US. */
    val region: String? = null,
    /** Postal or ZIP code; required for the US. */
    val postalCode: String? = null,
    /** Second street line. */
    val line2: String? = null,
) {
    internal fun toDomain() = Address(line1, city, region, postalCode, CountryCode(country), line2)
}

/** Rounding policy of a quote. */
data class RoundingBody(
    /** Per line or per invoice. */
    val level: RoundingLevel = RoundingPolicy.DEFAULT.level,
    /** A `java.math.RoundingMode` name. */
    val mode: RoundingMode = RoundingPolicy.DEFAULT.mode,
)

/**
 * `POST /v1/transactions/{id}/refunds`: either `{"full": true}` for everything not yet refunded, or a `currency` and
 * the `lines` to credit. A body that says neither is refused, so a truncated request can never become a full refund.
 */
data class RefundRequestBody(
    /** True to refund everything that is left. */
    val full: Boolean = false,
    /** ISO 4217 code of the line amounts. */
    val currency: String? = null,
    /** Lines to credit. */
    val lines: List<LineRefundBody>? = null,
) {
    /** The domain request this body describes. */
    fun toDomain(): RefundRequest = validated {
        if (full) {
            require(currency == null && lines == null) { "A full refund takes no currency or lines" }
            RefundRequest.Full
        } else {
            require(currency != null && lines != null) {
                "A refund needs either \"full\": true, or a currency and the lines to credit"
            }
            require(lines.size <= MAX_LINES) { "A refund can have at most $MAX_LINES lines" }
            val refundCurrency = currencyOf(currency)
            RefundRequest.Lines(
                lines.map { LineRefund(LineId(it.lineId), Money(decimal(it.amount, "amount"), refundCurrency)) },
            )
        }
    }
}

/** How much to credit on one line. */
data class LineRefundBody(
    /** The line's id on the original quote. */
    val lineId: String,
    /** Amount in the terms the line was priced in, as a decimal string. */
    val amount: String,
)
