package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.service.TestcontainersConfiguration
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.matchesPattern
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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

/** The REST API end to end: real controller, service, sample rule table and PostgreSQL. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration::class)
class TransactionApiTest(
    @Autowired private val mvc: MockMvc,
) {
    private fun key() = "api-test-${UUID.randomUUID()}"

    private fun quoteBody(price: String = "100.00", state: String = "WA") = """
        {
          "currency": "USD",
          "transactionDate": "2026-01-15",
          "lines": [{"id": "seat", "taxCode": "SAAS", "unitPrice": "$price"}],
          "shipTo": {"line1": "100 Sample Street", "city": "Sampleville", "region": "$state",
                     "postalCode": "98000", "country": "US"}
        }
    """.trimIndent()

    private fun quote(body: String = quoteBody(), key: String = key()): ResultActionsDsl =
        mvc.post(BASE) {
            header(KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun quotedId(): String = quote().andReturn().response.getHeader("Location")!!.substringAfterLast('/')

    private fun committedId(): String = quotedId().also { id ->
        mvc.post("$BASE/$id/commit").andExpect { status { isOk() } }
    }

    private fun refund(id: String, body: String, key: String = key()): ResultActionsDsl =
        mvc.post("$BASE/$id/refunds") {
            header(KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun ResultActionsDsl.isProblem(statusCode: Int, type: String) = andExpect {
        status { isEqualTo(statusCode) }
        content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
        jsonPath("$.type") { value("urn:tax-engine:problem:$type") }
    }

    @Test
    fun `a quote is created with a location and per-jurisdiction tax`() {
        quote().andExpect {
            status { isCreated() }
            header { string("Location", matchesPattern(".*/v1/transactions/[0-9a-f-]{36}")) }
            jsonPath("$.status") { value("QUOTED") }
            jsonPath("$.provider") { value("rule-table") }
            jsonPath("$.subtotal") { value("100.00") }
            jsonPath("$.totalTax") { value("10.10") }
            jsonPath("$.grandTotal") { value("110.10") }
            jsonPath("$.netTax") { value("0.00") }
            jsonPath("$.lines[0].jurisdictions.length()") { value(2) }
            jsonPath("$.jurisdictions[0].ratePercent") { value("6.5") }
        }
    }

    @Test
    fun `internal fields are not exposed`() {
        quote().andExpect {
            jsonPath("$.idempotencyKey") { doesNotExist() }
            jsonPath("$.fingerprint") { doesNotExist() }
            jsonPath("$.version") { doesNotExist() }
        }
    }

    @Test
    fun `retrying a quote with the same key returns the same transaction`() {
        val key = key()
        val first = quote(key = key).andReturn().response.getHeader("Location")

        quote(key = key).andExpect {
            status { isCreated() }
            header { string("Location", first!!) }
        }
    }

    @Test
    fun `reusing a key for a different quote is refused`() {
        val key = key()
        quote(key = key).andExpect { status { isCreated() } }

        quote(quoteBody(price = "200.00"), key).isProblem(422, "idempotency-key-reused")
    }

    @Test
    fun `commit is idempotent and makes the tax reportable`() {
        val id = committedId()

        mvc.post("$BASE/$id/commit").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("COMMITTED") }
            jsonPath("$.netTax") { value("10.10") }
        }
    }

    @Test
    fun `a voided transaction cannot be committed`() {
        val id = quotedId()
        mvc.post("$BASE/$id/void").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("VOIDED") }
        }

        mvc.post("$BASE/$id/commit").isProblem(409, "illegal-transition")
    }

    @Test
    fun `a partial refund credits tax pro rata and a full refund credits the rest`() {
        val id = committedId()

        refund(id, """{"currency": "USD", "lines": [{"lineId": "seat", "amount": "50.00"}]}""").andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("PARTIALLY_REFUNDED") }
            jsonPath("$.refunds[0].totalTax") { value("5.05") }
            jsonPath("$.netTax") { value("5.05") }
        }
        refund(id, """{"full": true}""").andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("REFUNDED") }
            jsonPath("$.refunds.length()") { value(2) }
            jsonPath("$.netTax") { value("0.00") }
        }
    }

    @Test
    fun `retrying a refund with the same key does not credit twice`() {
        val id = committedId()
        val key = key()
        val body = """{"currency": "USD", "lines": [{"lineId": "seat", "amount": "10.00"}]}"""
        refund(id, body, key).andExpect { status { isCreated() } }

        refund(id, body, key).andExpect {
            status { isCreated() }
            jsonPath("$.refunds.length()") { value(1) }
        }
    }

    @Test
    fun `refunding more than was charged is refused`() {
        refund(committedId(), """{"currency": "USD", "lines": [{"lineId": "seat", "amount": "100.01"}]}""")
            .isProblem(422, "invalid-refund")
    }

    @Test
    fun `a refund body that says nothing is not a full refund`() {
        val id = committedId()

        refund(id, "{}").isProblem(400, "invalid-request")

        mvc.get("$BASE/$id").andExpect { jsonPath("$.status") { value("COMMITTED") } }
    }

    @Test
    fun `an unknown transaction is a 404`() {
        mvc.get("$BASE/${UUID.randomUUID()}").isProblem(404, "transaction-not-found")
    }

    @Test
    fun `an address the provider does not cover is a 422 without the street`() {
        quote(quoteBody(state = "ZZ")).isProblem(422, "unsupported-address").andExpect {
            jsonPath("$.detail") { value(containsString("US/ZZ/98000")) }
            content { string(org.hamcrest.Matchers.not(containsString("Sample Street"))) }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["1e999999999", "-1.00", "NaN", "", "1,00", "1234567890123456"])
    fun `amounts that are not plain bounded decimals are refused`(price: String) {
        quote(quoteBody(price = price)).isProblem(400, "invalid-request")
    }

    @Test
    fun `an unknown currency is a 400`() {
        quote(quoteBody().replace("USD", "ZZQ")).isProblem(400, "invalid-request")
    }

    @Test
    fun `an idempotency key with spaces is a 400`() {
        quote(key = "not a key").isProblem(400, "invalid-request")
    }

    @Test
    fun `a missing idempotency key is a problem detail too`() {
        mvc.post(BASE) {
            contentType = MediaType.APPLICATION_JSON
            content = quoteBody()
        }.andExpect {
            status { isBadRequest() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
        }
    }

    @Test
    fun `the OpenAPI document describes every endpoint`() {
        mvc.get("/v3/api-docs").andExpect {
            status { isOk() }
            listOf("", "/{id}", "/{id}/commit", "/{id}/void", "/{id}/refunds").forEach { path ->
                jsonPath("$.paths['$BASE$path']") { exists() }
            }
        }
    }

    private companion object {
        const val BASE = "/v1/transactions"
        const val KEY_HEADER = "Idempotency-Key"
    }
}
