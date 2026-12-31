package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.service.TestcontainersConfiguration
import org.hamcrest.Matchers.endsWith
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID

/**
 * Subscription endpoints end to end: real controller, services, sample rule table and PostgreSQL. In April 2026 an
 * address in ZIP 980xx owes 6.5% state + 3.7% city; one in ZIP 992xx owes the state rate only.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration::class)
class SubscriptionApiTest(
    @Autowired private val mvc: MockMvc,
) {
    /** Tests share one database, so each gets its own subscription. */
    private val base = "/v1/subscriptions/sub-${UUID.randomUUID()}"

    private fun terms(zip: String = "98000", currency: String = "USD") = """
        {"currency": "$currency",
         "shipTo": {"line1": "100 Sample Street", "city": "Sampleville", "region": "WA",
                    "postalCode": "$zip", "country": "US"}}
    """.trimIndent()

    private fun items(price: String) = """[{"id": "plan", "taxCode": "SAAS", "unitPrice": "$price"}]"""

    private fun period(start: String = "2026-04-01", end: String = "2026-05-01") =
        """{"start": "$start", "end": "$end"}"""

    private fun invoiceBody(price: String = "20.00", terms: String = terms()) =
        """{"period": ${period()}, "items": ${items(price)}, "terms": $terms}"""

    private fun upgradeBody(price: String = "50.00", terms: String = terms(), periodEnd: String = "2026-05-01") = """
        {"period": ${period(end = periodEnd)}, "effectiveDate": "2026-04-16", "terms": $terms,
         "end": ["plan"], "start": ${items(price)}}
    """.trimIndent()

    private fun create(path: String, key: String, body: String): ResultActionsDsl =
        mvc.post("$base/$path") {
            header(KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    /** Bills and commits April at 20.00; returns the transaction id. */
    private fun paidApril(): String {
        val location = create("invoices", "inv-april", invoiceBody())
            .andExpect { status { isCreated() } }
            .andReturn().response.getHeader("Location")!!
        val id = location.substringAfterLast('/')
        mvc.post("/v1/transactions/$id/commit").andExpect { status { isOk() } }
        return id
    }

    private fun ResultActionsDsl.isProblem(statusCode: Int, type: String) = andExpect {
        status { isEqualTo(statusCode) }
        content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
        jsonPath("$.type") { value("urn:tax-engine:problem:$type") }
    }

    @Test
    fun `an invoice is quoted as a transaction, and retrying it returns the same one`() {
        val first = create("invoices", "inv-april", invoiceBody()).andExpect {
            status { isCreated() }
            jsonPath("$.period.end") { value("2026-05-01") }
            jsonPath("$.transaction.status") { value("QUOTED") }
            jsonPath("$.transaction.totalTax") { value("2.04") }
        }.andReturn().response.getHeader("Location")!!

        create("invoices", "inv-april", invoiceBody()).andExpect {
            header { string("Location", first) }
        }
    }

    @Test
    fun `billing the same days under another invoice id is a 409`() {
        create("invoices", "inv-april", invoiceBody()).andExpect { status { isCreated() } }

        create("invoices", "inv-again", invoiceBody()).isProblem(409, "already-billed")
    }

    @Test
    fun `reusing an invoice id for different items is refused`() {
        create("invoices", "inv-april", invoiceBody()).andExpect { status { isCreated() } }

        create("invoices", "inv-april", invoiceBody(price = "25.00")).isProblem(422, "idempotency-key-reused")
    }

    @Test
    fun `a trial conversion bills a period anchored on the conversion date`() {
        val body = """
            {"conversionDate": "2026-04-01", "interval": "MONTHLY", "items": ${items("20.00")}, "terms": ${terms()}}
        """.trimIndent()

        create("trial-conversion", "inv-converted", body).andExpect {
            status { isCreated() }
            jsonPath("$.period.start") { value("2026-04-01") }
            jsonPath("$.period.end") { value("2026-05-01") }
            jsonPath("$.transaction.totalTax") { value("2.04") }
        }
    }

    @Test
    fun `an upgrade is quoted with previewed credits and then committed`() {
        val original = paidApril()

        create("changes", "up", upgradeBody()).andExpect {
            status { isCreated() }
            header { string("Location", endsWith("$base/changes/up")) }
            jsonPath("$.status") { value("QUOTED") }
            jsonPath("$.netDue") { value("16.54") }
            jsonPath("$.credits[0].transactionId") { value(original) }
            jsonPath("$.credits[0].total") { value("11.02") }
            jsonPath("$.charge.grandTotal") { value("27.56") }
        }
        repeat(2) {
            mvc.post("$base/changes/up/commit").andExpect {
                status { isOk() }
                jsonPath("$.status") { value("COMMITTED") }
                jsonPath("$.netDue") { value("16.54") }
            }
        }
        mvc.get("$base/changes/up").andExpect { jsonPath("$.status") { value("COMMITTED") } }
        mvc.get("/v1/transactions/$original").andExpect { jsonPath("$.netTax") { value("1.02") } }
    }

    @Test
    fun `an abandoned change credits nothing and cannot be committed`() {
        paidApril()
        create("changes", "up", upgradeBody()).andExpect { status { isCreated() } }

        mvc.post("$base/changes/up/abandon").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("ABANDONED") }
            jsonPath("$.netDue") { value("0.00") }
            jsonPath("$.credits.length()") { value(0) }
        }

        mvc.post("$base/changes/up/commit").isProblem(409, "change-closed")
    }

    @Test
    fun `an open change blocks the next one, and its id cannot be reused`() {
        paidApril()
        create("changes", "up", upgradeBody()).andExpect { status { isCreated() } }

        create("changes", "second", upgradeBody()).isProblem(409, "change-in-progress")
        create("changes", "up", upgradeBody(price = "60.00")).isProblem(422, "idempotency-key-reused")
    }

    @Test
    fun `an address correction re-taxes the invoice and returns a change`() {
        val wrong = paidApril()

        create("address-corrections", "fix", """{"transactionId": "$wrong", "terms": ${terms(zip = "99200")}}""")
            .andExpect {
                status { isCreated() }
                header { string("Location", endsWith("$base/changes/fix")) }
                jsonPath("$.netDue") { value("-0.74") }
                jsonPath("$.charge.transactionDate") { value("2026-04-01") }
            }
    }

    @Test
    fun `changing an invoice that is still unpaid is a 409`() {
        create("invoices", "inv-april", invoiceBody()).andExpect { status { isCreated() } }

        create("changes", "up", upgradeBody()).isProblem(409, "pending-charge")
    }

    @Test
    fun `changing something never billed is a 422`() {
        create("changes", "up", upgradeBody()).isProblem(422, "not-billed")
    }

    @Test
    fun `a change that disagrees with what was billed is a 422, not a server error`() {
        paidApril()

        create("changes", "eur", upgradeBody(terms = terms(currency = "EUR"))).isProblem(422, "billing-mismatch")
        create("changes", "long", upgradeBody(periodEnd = "2026-06-01")).isProblem(422, "billing-mismatch")
    }

    @Test
    fun `an unknown change is a 404`() {
        mvc.get("$base/changes/missing").isProblem(404, "change-not-found")
    }

    @Test
    fun `invalid items and terms are a 400 before anything is quoted`() {
        create("invoices", "inv-empty", """{"period": ${period()}, "items": [], "terms": ${terms()}}""")
            .isProblem(400, "invalid-request")
        val backwards = period(start = "2026-05-01", end = "2026-04-01")
        create("invoices", "inv-backwards", """{"period": $backwards, "items": [], "terms": ${terms()}}""")
            .isProblem(400, "invalid-request")
        create("invoices", "inv-nowhere", invoiceBody(terms = """{"currency": "USD"}"""))
            .isProblem(400, "invalid-request")
    }

    @Test
    fun `an idempotency key that is not a valid invoice id is a 400`() {
        create("invoices", "inv:1", invoiceBody()).isProblem(400, "invalid-request")
    }

    @Test
    fun `the OpenAPI document describes every subscription endpoint`() {
        val root = "/v1/subscriptions/{subscriptionId}"
        mvc.get("/v3/api-docs").andExpect {
            status { isOk() }
            listOf(
                "/invoices",
                "/trial-conversion",
                "/changes",
                "/address-corrections",
                "/changes/{changeId}",
                "/changes/{changeId}/commit",
                "/changes/{changeId}/abandon",
            ).forEach { jsonPath("$.paths['$root$it']") { exists() } }
        }
    }

    private companion object {
        const val KEY_HEADER = "Idempotency-Key"
    }
}
