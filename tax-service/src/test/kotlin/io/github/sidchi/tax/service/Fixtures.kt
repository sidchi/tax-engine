package io.github.sidchi.tax.service

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.RoundingLevel
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.Currency
import java.util.UUID

/** Synthetic requests against the sample rule table. Addresses and rates are made-up samples, not tax data. */
object Fixtures {
    private val date: LocalDate = LocalDate.of(2026, 1, 15)

    val usAddress = Address("100 Sample Street", "Sampleville", "WA", "98000", CountryCode.US)
    val deAddress = Address("Beispielweg 1", "Musterstadt", null, "10115", CountryCode("DE"))
    val jpAddress = Address("1-1 Sample", "Sample City", null, "100-0001", CountryCode("JP"))

    /** seat 100.00 → 6.50 + 3.60; addon 19.99 → 1.30 + 0.72. Total tax 12.12 USD. */
    fun waRequest(
        seat: String = "100.00",
        addon: String = "19.99",
        address: Address = usAddress,
        transactionDate: LocalDate = date,
    ) = TaxRequest(
        currency = Currency.getInstance("USD"),
        transactionDate = transactionDate,
        lines = listOf(line("seat", seat, "USD"), line("addon", addon, "USD")),
        shipTo = address,
        billTo = null,
    )

    /** Tax-inclusive EUR with per-invoice rounding: plan 119.00 at 19% → 19.00; e-book 10.70 at 7% → 0.70. */
    fun deRequest() = TaxRequest(
        currency = Currency.getInstance("EUR"),
        transactionDate = date,
        lines = listOf(line("plan", "119.00", "EUR"), line("ebook", "10.70", "EUR", "DIGITAL.EBOOK")),
        shipTo = null,
        billTo = deAddress,
        pricingMode = PricingMode.TAX_INCLUSIVE,
        rounding = RoundingPolicy(RoundingLevel.PER_INVOICE, RoundingMode.HALF_EVEN),
    )

    /** A key no other test uses, since tests share one database. */
    fun uniqueKey(prefix: String = "test") = IdempotencyKey("$prefix-${UUID.randomUUID()}")

    fun usd(amount: String) = Money.of(amount, "USD")

    fun eur(amount: String) = Money.of(amount, "EUR")

    private fun line(id: String, price: String, currency: String, code: String = "SAAS") =
        TaxableLine(LineId(id), ProductTaxCode(code), Money(BigDecimal(price), Currency.getInstance(currency)))
}
