package io.github.sidchi.tax.provider.vertex

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.github.tomakehurst.wiremock.stubbing.Scenario
import com.github.tomakehurst.wiremock.verification.LoggedRequest
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.TaxRate
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.vertex.VertexFixtures.resource
import io.github.sidchi.tax.provider.vertex.VertexFixtures.tree
import io.github.sidchi.tax.provider.vertex.VertexFixtures.usd
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.math.BigDecimal
import java.time.Duration

/**
 * End-to-end behavior over HTTP against a WireMock stub of the provider: token handling, the three sale message
 * types, and how every class of failure surfaces. Fixtures are synthetic; see `src/test/resources/vertex`.
 */
class VertexTaxProviderSpec : FunSpec({
    val server = WireMockServer(options().dynamicPort())
    val tokenPath = VertexConfig.DEFAULT_TOKEN_PATH
    val suppliesPath = VertexConfig.DEFAULT_SUPPLIES_PATH
    val waResponse = resource("response-wa-quotation.json")

    beforeSpec { server.start() }
    afterSpec { server.stop() }
    beforeTest {
        server.resetAll()
        server.stubFor(
            post(urlEqualTo(tokenPath)).willReturn(
                okJson("""{"access_token":"sample-token","token_type":"bearer","expires_in":1200}"""),
            ),
        )
    }

    fun provider(clock: MutableClock = MutableClock(), timeout: Duration = Duration.ofSeconds(2)) =
        VertexTaxProvider(VertexFixtures.config(server.baseUrl(), timeout), clock)

    fun stubSupplies(body: String, status: Int = 200) {
        server.stubFor(
            post(urlEqualTo(suppliesPath)).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
            ),
        )
    }

    fun requests(path: String): List<LoggedRequest> = server.findAll(postRequestedFor(urlEqualTo(path)))

    test("quotes through the provider: its rates, the engine's cents, exempt lines kept with no levies") {
        stubSupplies(waResponse)
        val taxProvider: TaxProvider = provider()

        val quote = taxProvider.quote(VertexFixtures.waRequest)

        taxProvider.id shouldBe VertexConfig.DEFAULT_ID
        quote.lines.map { it.tax } shouldContainExactly listOf(usd("9.09"), usd("6.06"), usd("0"))
        quote.line(LineId("training-3")).shouldNotBeNull().jurisdictions.shouldBeEmpty()
        quote.totalTax shouldBe usd("15.15")
        quote.grandTotal shouldBe usd("215.12")
        quote.jurisdictions.map { Triple(it.levy.jurisdiction.level, it.levy.rate, it.tax) } shouldContainExactly
            listOf(
                Triple(JurisdictionLevel.STATE, TaxRate.ofPercent("6.5"), usd("9.75")),
                Triple(JurisdictionLevel.CITY, TaxRate.ofPercent("3.6"), usd("5.40")),
            )
    }

    test("sends the mapped body with a bearer token from a client-credentials grant") {
        stubSupplies(waResponse)

        provider().quote(VertexFixtures.waRequest)

        val call = requests(suppliesPath).single()
        call.getHeader("Authorization") shouldBe "Bearer sample-token"
        tree(call.bodyAsString) shouldBe tree(resource("request-wa-quotation.json"))
        val form = requests(tokenPath).single().bodyAsString
        form shouldContain "grant_type=client_credentials"
        form shouldContain "client_id=sample-client"
    }

    test("reuses the token until shortly before it expires, then fetches a new one") {
        stubSupplies(waResponse)
        val clock = MutableClock()
        val taxProvider = provider(clock)

        taxProvider.quote(VertexFixtures.waRequest)
        clock.advance(Duration.ofSeconds(1200 - 60 - 1))
        taxProvider.quote(VertexFixtures.waRequest)
        requests(tokenPath) shouldHaveSize 1

        clock.advance(Duration.ofSeconds(1))
        taxProvider.quote(VertexFixtures.waRequest)
        requests(tokenPath) shouldHaveSize 2
    }

    test("a token rejected before its stated expiry is replaced once and the call retried") {
        server.stubFor(
            post(urlEqualTo(suppliesPath)).inScenario("revoked").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(401))
                .willSetStateTo("token-replaced"),
        )
        server.stubFor(
            post(urlEqualTo(suppliesPath)).inScenario("revoked").whenScenarioStateIs("token-replaced")
                .willReturn(okJson(waResponse)),
        )

        provider().quote(VertexFixtures.waRequest).totalTax shouldBe usd("15.15")

        requests(tokenPath) shouldHaveSize 2
        requests(suppliesPath) shouldHaveSize 2
    }

    test("authentication that keeps failing is an outage, not a retry loop") {
        stubSupplies("", status = 401)

        shouldThrow<TaxProviderException.Unavailable> { provider().quote(VertexFixtures.waRequest) }

        requests(suppliesPath) shouldHaveSize 2
    }

    test("a failing token endpoint is an outage, and the message never contains the secret") {
        server.stubFor(post(urlEqualTo(tokenPath)).willReturn(aResponse().withStatus(401)))

        val error = shouldThrow<TaxProviderException.Unavailable> { provider().quote(VertexFixtures.waRequest) }

        error.message shouldContain "token endpoint returned HTTP 401"
        error.message shouldNotContain VertexFixtures.credentials.clientSecret
        requests(suppliesPath).shouldBeEmpty()
    }

    test("throttling and server errors are outages the resilience layer can retry or route around") {
        listOf(408, 429, 500, 503).forEach { status ->
            stubSupplies("""{"errors":[]}""", status)

            val error = shouldThrow<TaxProviderException.Unavailable> { provider().quote(VertexFixtures.waRequest) }

            error.reason shouldBe "HTTP $status"
        }
    }

    test("a slow provider times out instead of stalling the caller") {
        server.stubFor(post(urlEqualTo(suppliesPath)).willReturn(okJson(waResponse).withFixedDelay(1_500)))

        val error = shouldThrow<TaxProviderException.Unavailable> {
            provider(timeout = Duration.ofMillis(300)).quote(VertexFixtures.waRequest)
        }

        error.reason shouldContain "timed out"
    }

    test("an unreachable provider is an outage") {
        val closedPort = WireMockServer(options().dynamicPort()).run {
            start()
            port().also { stop() }
        }
        val unreachable = VertexTaxProvider(VertexFixtures.config("http://localhost:$closedPort"), MutableClock())

        shouldThrow<TaxProviderException.Unavailable> { unreachable.quote(VertexFixtures.waRequest) }
    }

    test("a request the provider refuses is rejected with its error codes but without the free text") {
        stubSupplies(
            """{"errors":[{"code":"ADDRESS_UNRESOLVED","detail":"Cannot resolve 100 Sample Street, Sampleville"}]}""",
            status = 400,
        )

        val error = shouldThrow<TaxProviderException.Rejected> { provider().quote(VertexFixtures.waRequest) }

        error.reason shouldBe "HTTP 400 (ADDRESS_UNRESOLVED)"
        error.message shouldNotContain "Sample Street"
    }

    test("a malformed or incomplete success body is an invalid response, never a zero-tax quote") {
        stubSupplies("""{"data": {"lineItems": [""")
        shouldThrow<TaxProviderException.InvalidResponse> {
            provider().quote(VertexFixtures.waRequest)
        }.reason shouldContain "unreadable JSON"

        listOf("""{"data": {"lineItems": []}}""", "", "null").forEach { body ->
            stubSupplies(body)
            shouldThrow<TaxProviderException.InvalidResponse> {
                provider().quote(VertexFixtures.waRequest)
            }.reason shouldBe "unexpected response shape"
        }
    }

    test("a provider whose reported tax disagrees with its own rates fails loudly") {
        stubSupplies(waResponse.replace("\"totalTax\": 9.09", "\"totalTax\": 9.50"))

        val error = shouldThrow<TaxProviderException.InvalidResponse> { provider().quote(VertexFixtures.waRequest) }

        error.reason shouldContain "line sub-1"
    }

    test("an invoice sends the INVOICE message type with its document number") {
        stubSupplies(waResponse)

        provider().invoice(VertexFixtures.waRequest, "INV-SAMPLE-0001").totalTax shouldBe usd("15.15")

        val body = tree(requests(suppliesPath).single().bodyAsString)
        body["saleMessageType"].asText() shouldBe "INVOICE"
        body["documentNumber"].asText() shouldBe "INV-SAMPLE-0001"
    }

    test("distribute tax returns the provider's split of the tax the caller already charged") {
        val request = VertexFixtures.waRequest.copy(lines = listOf(VertexFixtures.line("sub-1", "100.00")))
        stubSupplies(
            """
            {"data": {"totalTax": 10.00, "lineItems": [{"lineItemNumber": 1, "lineItemId": "sub-1", "totalTax": 10.00,
              "taxes": [
                {"taxResult": "TAXABLE", "effectiveRate": 0.0645, "calculatedTax": 6.45,
                 "jurisdiction": {"jurisdictionType": "STATE", "jurisdictionId": 53, "value": "SAMPLE STATE"}},
                {"taxResult": "TAXABLE", "effectiveRate": 0.0355, "calculatedTax": 3.55,
                 "jurisdiction": {"jurisdictionType": "CITY", "jurisdictionId": 990001, "value": "SAMPLE CITY"}}
              ]}]}}
            """.trimIndent(),
        )

        val quote = provider().distributeTax(request, "INV-SAMPLE-0002", mapOf(LineId("sub-1") to usd("10.00")))

        quote.totalTax shouldBe usd("10.00")
        quote.lines.single().jurisdictions.map { it.tax } shouldContainExactly listOf(usd("6.45"), usd("3.55"))
        val body = tree(requests(suppliesPath).single().bodyAsString)
        body["saleMessageType"].asText() shouldBe "DISTRIBUTE_TAX"
        body["lineItems"][0]["inputTotalTax"].decimalValue().compareTo(BigDecimal("10.00")) shouldBe 0
    }

    test("distribute tax needs charged tax for exactly the request's lines, in whole minor units") {
        val taxProvider = provider()

        shouldThrow<IllegalArgumentException> {
            taxProvider.distributeTax(VertexFixtures.waRequest, "INV-1", mapOf(LineId("sub-1") to usd("1.00")))
        }
        val request = VertexFixtures.waRequest.copy(lines = listOf(VertexFixtures.line("sub-1", "100.00")))
        shouldThrow<IllegalArgumentException> {
            taxProvider.distributeTax(request, "INV-1", mapOf(LineId("sub-1") to usd("1.005")))
        }
        shouldThrow<IllegalArgumentException> {
            taxProvider.distributeTax(request, " ", mapOf(LineId("sub-1") to usd("1.00")))
        }
        requests(suppliesPath).shouldBeEmpty()
    }
})
