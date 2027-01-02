package io.github.sidchi.tax.service.nexus

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.nexus.Obligation
import io.github.sidchi.tax.service.Fixtures.uniqueKey
import io.github.sidchi.tax.service.Fixtures.usd
import io.github.sidchi.tax.service.TestcontainersConfiguration
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.LocalDate
import java.util.Currency
import java.util.concurrent.CompletableFuture

/**
 * Nexus wired into the service, against PostgreSQL and the sample rule table: registered in Washington (state only),
 * with a 250.00 threshold in California. The ledger is shared, so each test sells in a year of its own.
 */
@SpringBootTest(
    properties = [
        "tax-engine.nexus.enabled=true",
        "tax-engine.nexus.registrations[0].country=US",
        "tax-engine.nexus.registrations[0].level=STATE",
        "tax-engine.nexus.registrations[0].code=US-WA",
        "tax-engine.nexus.registrations[0].name=Washington (sample)",
        "tax-engine.nexus.registrations[0].from=2020-01-01",
        "tax-engine.nexus.thresholds[0].country=US",
        "tax-engine.nexus.thresholds[0].level=STATE",
        "tax-engine.nexus.thresholds[0].code=US-CA",
        "tax-engine.nexus.thresholds[0].name=California (sample)",
        "tax-engine.nexus.thresholds[0].sales-amount=250.00",
    ],
)
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration::class)
class NexusIntegrationTest(
    @Autowired private val transactions: TransactionService,
    @Autowired private val crossings: ThresholdCrossingLog,
    @Autowired private val mvc: MockMvc,
) {
    private val california = Address("1 Sample Avenue", "Sample Town", "CA", "90001", CountryCode.US)

    private fun request(price: String, date: LocalDate) = TaxRequest(
        currency = Currency.getInstance("USD"),
        transactionDate = date,
        lines = listOf(TaxableLine(LineId("box"), ProductTaxCode("GENERAL"), usd(price))),
        shipTo = california,
        billTo = null,
    )

    private fun quote(price: String, date: LocalDate) = transactions.quote(uniqueKey("nexus"), request(price, date))

    private fun sell(price: String, date: LocalDate) = transactions.commit(quote(price, date).id)

    private fun TaxTransaction.reasons() = nexus?.decisions.orEmpty().map { it.obligation }.toSet()

    private fun crossingsOn(date: LocalDate) = crossings.findAll().filter { it.asOf == date }

    @Test
    fun `sales below a threshold are untaxed, and the sale that reaches it starts collection`() {
        val date = LocalDate.of(2030, 1, 10)
        val first = sell("100.00", date)
        first.quote.totalTax shouldBe usd("0.00")
        first.reasons() shouldBe setOf(Obligation.BELOW_THRESHOLD, Obligation.NOT_REGISTERED)

        val second = sell("150.00", date)
        transactions.commit(second.id) // a retried commit counts once

        crossingsOn(date).single().let {
            it.transactionId shouldBe second.id
            it.sales.toPlainString() shouldBe "250.00"
            it.transactionCount shouldBe 2
        }
        val third = quote("100.00", date)
        third.nexus?.decisions?.first()?.obligation shouldBe Obligation.THRESHOLD_EXCEEDED
        third.quote.totalTax.isZero shouldBe false
        // What was explained at quote time is stored, not recomputed.
        transactions.find(first.id).nexus shouldBe first.nexus
    }

    @Test
    fun `a refund or a void takes the sale back out of the threshold`() {
        val refundDate = LocalDate.of(2032, 1, 10)
        val refunded = sell("300.00", refundDate)
        transactions.refund(refunded.id, IdempotencyKey("refund-1"), RefundRequest.Full)
        val voidDate = LocalDate.of(2034, 1, 10)
        transactions.void(sell("300.00", voidDate).id)

        quote("10.00", refundDate).reasons() shouldBe setOf(Obligation.BELOW_THRESHOLD, Obligation.NOT_REGISTERED)
        quote("10.00", voidDate).reasons() shouldBe setOf(Obligation.BELOW_THRESHOLD, Obligation.NOT_REGISTERED)
    }

    @Test
    fun `two commits that only together cross the threshold report it exactly once`() {
        (0 until 5).forEach { round ->
            val date = LocalDate.of(2040 + round * 2, 1, 10)
            val quotes = List(2) { quote("150.00", date) }

            quotes.map { CompletableFuture.supplyAsync { transactions.commit(it.id) } }.forEach { it.join() }

            crossingsOn(date) shouldHaveSize 1
        }
    }

    @Test
    fun `the API explains each levy and lists crossings`() {
        val date = LocalDate.of(2026, 1, 15)
        mvc.post("/v1/transactions") {
            header("Idempotency-Key", uniqueKey("api").value)
            contentType = MediaType.APPLICATION_JSON
            content = """
                {"currency": "USD", "transactionDate": "$date",
                 "lines": [{"id": "seat", "taxCode": "SAAS", "unitPrice": "100.00"}],
                 "shipTo": {"line1": "100 Sample Street", "city": "Sampleville", "region": "WA",
                            "postalCode": "98000", "country": "US"}}
            """.trimIndent()
        }.andExpect {
            status { isCreated() }
            jsonPath("$.totalTax") { value("6.50") }
            jsonPath("$.nexus[0].reason") { value("REGISTERED") }
            jsonPath("$.nexus[1].collected") { value(false) }
            jsonPath("$.nexus[1].reason") { value("NOT_REGISTERED") }
        }
        sell("260.00", LocalDate.of(2060, 1, 10))

        mvc.get("/v1/nexus/crossings").andExpect {
            status { isOk() }
            jsonPath("$[?(@.asOf == '2060-01-10')].code") { value("US-CA") }
        }
    }
}
