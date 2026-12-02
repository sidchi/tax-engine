package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.provider.ProviderId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.net.URI
import java.time.Duration

class VertexConfigSpec : FunSpec({
    test("never prints the client secret, even through the config's generated toString") {
        val config = VertexFixtures.config()

        config.credentials.toString() shouldBe "ClientCredentials(clientId=sample-client, clientSecret=****)"
        config.toString() shouldNotContain "sample-secret-not-real"
        config.toString() shouldContain "SAMPLE-CO"
    }

    test("reads credentials from the environment and names a missing variable without guessing a value") {
        val env = mapOf("VERTEX_CLIENT_ID" to "env-client", "VERTEX_CLIENT_SECRET" to "env-secret")

        val credentials = ClientCredentials.fromEnvironment(environment = env::get)
        credentials.clientId shouldBe "env-client"
        credentials.clientSecret shouldBe "env-secret"

        shouldThrow<IllegalArgumentException> {
            ClientCredentials.fromEnvironment(environment = mapOf("VERTEX_CLIENT_ID" to "env-client")::get)
        }.message shouldBe "Environment variable VERTEX_CLIENT_SECRET is not set"
    }

    test("resolves endpoint paths against the base URL and defaults to the public API's shape") {
        val config = VertexFixtures.config("https://tax.example.com")

        config.tokenUri shouldBe URI("https://tax.example.com/oauth20/token")
        config.suppliesUri shouldBe URI("https://tax.example.com/vertex-ws/v2/supplies")
        config.providerId shouldBe ProviderId("vertex")
    }

    test("rejects configuration that could only fail at runtime") {
        val valid = VertexFixtures.config()

        shouldThrow<IllegalArgumentException> { valid.copy(baseUrl = URI("tax.example.com")) }
        shouldThrow<IllegalArgumentException> { valid.copy(baseUrl = URI("ftp://tax.example.com")) }
        shouldThrow<IllegalArgumentException> { valid.copy(companyCode = " ") }
        shouldThrow<IllegalArgumentException> { valid.copy(requestTimeout = Duration.ZERO) }
        shouldThrow<IllegalArgumentException> { valid.copy(suppliesPath = "supplies") }
        shouldThrow<IllegalArgumentException> { ClientCredentials("id", "") }
        shouldThrow<IllegalArgumentException> { ProductClassMapping(emptyMap()) }
    }
})
