package io.github.sidchi.tax.provider.vertex

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Discount
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.provider.vertex.wire.VertexJson
import java.math.BigDecimal
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Currency

/** Synthetic fixtures. Every address, company code, credential and rate here is a made-up sample. */
object VertexFixtures {
    val waAddress = Address("100 Sample Street", "Sampleville", "WA", "98000", CountryCode.US)
    val deAddress = Address("Beispielweg 1", "Musterstadt", null, "10115", CountryCode("DE"), line2 = "Hinterhaus")
    val date: LocalDate = LocalDate.of(2026, 1, 15)

    /** Obviously fake; the adapter never needs real credentials to be tested. */
    val credentials = ClientCredentials("sample-client", "sample-secret-not-real")

    val productClasses = ProductClassMapping(
        mapOf(
            ProductTaxCode("SAAS") to "SAMPLE-SAAS",
            ProductTaxCode("SERVICE") to "SAMPLE-TRAINING",
            ProductTaxCode("DIGITAL") to "SAMPLE-DIGITAL",
        ),
    )

    fun config(baseUrl: String = "http://localhost:8089", timeout: Duration = Duration.ofSeconds(2)) = VertexConfig(
        baseUrl = URI(baseUrl),
        credentials = credentials,
        companyCode = "SAMPLE-CO",
        productClasses = productClasses,
        requestTimeout = timeout,
    )

    @Suppress("LongParameterList")
    fun line(
        id: String,
        price: String,
        quantity: String = "1",
        taxCode: String = "SAAS",
        currency: String = "USD",
        discounts: List<Discount> = emptyList(),
    ) = TaxableLine(LineId(id), ProductTaxCode(taxCode), Money.of(price, currency), BigDecimal(quantity), discounts)

    /** A US tax-exclusive request: a discounted subscription, a 3-seat add-on and an exempt training line. */
    val waRequest = TaxRequest(
        currency = Currency.getInstance("USD"),
        transactionDate = date,
        lines = listOf(
            line("sub-1", "100.00", discounts = listOf(Discount.Percentage(BigDecimal("0.10")))),
            line("addon-2", "19.99", quantity = "3"),
            line("training-3", "50.00", taxCode = "SERVICE"),
        ),
        shipTo = waAddress,
        billTo = null,
    )

    /** An EU tax-inclusive request sourced from the bill-to address, as for a digital sale. */
    val deRequest = TaxRequest(
        currency = Currency.getInstance("EUR"),
        transactionDate = date,
        lines = listOf(line("ebook-1", "9.99", quantity = "2", taxCode = "DIGITAL.EBOOK", currency = "EUR")),
        shipTo = null,
        billTo = deAddress,
        pricingMode = PricingMode.TAX_INCLUSIVE,
    )

    fun resource(name: String): String =
        checkNotNull(VertexFixtures::class.java.getResource("/vertex/$name")) { "Missing fixture $name" }.readText()

    private val plainJson = ObjectMapper()

    /** Parses [json] for structural comparison: field order and whitespace don't matter, values do. */
    fun tree(json: String): JsonNode = plainJson.readTree(json)

    /** What the adapter puts on the wire for [value], as a tree. */
    fun wireTree(value: Any): JsonNode = tree(VertexJson.mapper.writeValueAsString(value))

    fun usd(amount: String) = Money.of(amount, "USD")

    fun eur(amount: String) = Money.of(amount, "EUR")
}

/** A clock tests can move forward, to expire access tokens without waiting. */
class MutableClock(var now: Instant = Instant.parse("2026-01-15T10:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(duration: Duration) {
        now += duration
    }
}
