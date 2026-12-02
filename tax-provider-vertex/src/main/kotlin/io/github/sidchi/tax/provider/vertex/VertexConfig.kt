package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.provider.ProviderId
import java.net.URI
import java.time.Duration

/**
 * Everything the Vertex-style adapter needs to reach one provider deployment.
 *
 * The paths default to the shape of the public O Series REST v2 documentation (an OAuth 2.0 token endpoint and a
 * `supplies` endpoint that takes a `saleMessageType` of quotation, invoice or distribute tax). They are configurable
 * because hosted and on-premise deployments differ, and because the WireMock stub in the tests is the contract this
 * adapter is verified against, not a live provider. [toString] redacts the client secret.
 */
public data class VertexConfig(
    /** Scheme, host and port of the provider, e.g. `https://tax.example.com`. Paths are resolved against it. */
    public val baseUrl: URI,
    /** OAuth 2.0 client credentials. */
    public val credentials: ClientCredentials,
    /** The seller's company code, as configured in the provider. */
    public val companyCode: String,
    /** How the engine's product tax codes map to the provider's product classes. */
    public val productClasses: ProductClassMapping,
    /** Upper bound for connecting plus one HTTP exchange, for both the token and the tax calls. */
    public val requestTimeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    /** A token is refreshed this long before it expires, so it never expires in flight. */
    public val tokenRefreshMargin: Duration = Duration.ofSeconds(DEFAULT_REFRESH_MARGIN_SECONDS),
    /** Path of the OAuth 2.0 token endpoint. */
    public val tokenPath: String = DEFAULT_TOKEN_PATH,
    /** Path of the tax calculation endpoint. */
    public val suppliesPath: String = DEFAULT_SUPPLIES_PATH,
    /** The provider id used in errors, metrics and audit records. */
    public val providerId: ProviderId = DEFAULT_ID,
) {
    init {
        require(baseUrl.isAbsolute && baseUrl.scheme in setOf("http", "https")) {
            "Base URL must be an absolute http(s) URL, but was $baseUrl"
        }
        require(companyCode.isNotBlank()) { "Company code must not be blank" }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "Request timeout must be positive" }
        require(!tokenRefreshMargin.isNegative) { "Token refresh margin must not be negative" }
        require(tokenPath.startsWith("/") && suppliesPath.startsWith("/")) { "Endpoint paths must start with '/'" }
    }

    /** Absolute URL of the token endpoint. */
    internal val tokenUri: URI get() = baseUrl.resolve(tokenPath)

    /** Absolute URL of the tax calculation endpoint. */
    internal val suppliesUri: URI get() = baseUrl.resolve(suppliesPath)

    /** Defaults. */
    public companion object {
        /** The provider id used when none is given. */
        public val DEFAULT_ID: ProviderId = ProviderId("vertex")

        /** Default token endpoint path. */
        public const val DEFAULT_TOKEN_PATH: String = "/oauth20/token"

        /** Default tax calculation endpoint path. */
        public const val DEFAULT_SUPPLIES_PATH: String = "/vertex-ws/v2/supplies"

        private const val DEFAULT_TIMEOUT_SECONDS = 5L
        private const val DEFAULT_REFRESH_MARGIN_SECONDS = 60L
    }
}
