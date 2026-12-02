package io.github.sidchi.tax.provider.vertex

import com.fasterxml.jackson.core.JacksonException
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.vertex.wire.ErrorResponse
import io.github.sidchi.tax.provider.vertex.wire.SupplyRequest
import io.github.sidchi.tax.provider.vertex.wire.SupplyResponse
import io.github.sidchi.tax.provider.vertex.wire.VertexJson
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock

/**
 * Posts a [SupplyRequest] to the tax endpoint with a bearer token and classifies the outcome.
 *
 * | Response                                  | Outcome                                                  |
 * |-------------------------------------------|----------------------------------------------------------|
 * | 2xx with a readable body                  | the parsed [SupplyResponse]                              |
 * | 401                                       | token dropped, one retry with a fresh token              |
 * | 401 again, 403, 408, 429, 5xx             | [TaxProviderException.Unavailable]: retry or fall back   |
 * | other 4xx                                 | [TaxProviderException.Rejected]: the request is wrong    |
 * | 2xx with an unreadable body, anything else| [TaxProviderException.InvalidResponse]                   |
 *
 * There are no other retries here on purpose: backoff, retry budgets and circuit breaking are per-provider policy
 * that belongs in the resilience layer in front of every provider, not inside one adapter.
 */
internal class SuppliesClient(
    private val config: VertexConfig,
    private val exchange: HttpExchange,
    private val tokens: AccessTokenCache,
) {
    fun post(body: SupplyRequest): SupplyResponse {
        val payload = VertexJson.mapper.writeValueAsString(body)
        val first = send(payload, tokens.current())
        val response = if (first.statusCode() == HTTP_UNAUTHORIZED) {
            tokens.invalidate()
            send(payload, tokens.current())
        } else {
            first
        }
        if (response.statusCode() !in HttpExchange.SUCCESS) {
            throw failure(response)
        }
        return parse(response.body())
    }

    /**
     * Parses in two steps so the error says which kind of wrong the body is: not JSON at all (truncated, HTML from a
     * proxy), or JSON of the wrong shape (a field missing or mistyped). Parser messages can quote the body, which
     * echoes the request, so only the location and the kind of failure are kept.
     */
    private fun parse(body: String): SupplyResponse {
        val tree = try {
            // An empty or `null` body becomes `{}`, which then fails the shape check below instead of mapping to null.
            VertexJson.mapper.readTree(body).takeUnless { it.isMissingNode || it.isNull }
                ?: VertexJson.mapper.createObjectNode()
        } catch (e: JacksonException) {
            val where = e.location?.let { " at line ${it.lineNr}, column ${it.columnNr}" }.orEmpty()
            throw TaxProviderException.InvalidResponse(config.providerId, "unreadable JSON$where", e)
        }
        return try {
            VertexJson.mapper.treeToValue(tree, SupplyResponse::class.java)
        } catch (e: JacksonException) {
            throw TaxProviderException.InvalidResponse(config.providerId, "unexpected response shape", e)
        }
    }

    private fun send(payload: String, token: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(config.suppliesUri)
            .timeout(config.requestTimeout)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()
        return exchange.send(request, "tax request")
    }

    private fun failure(response: HttpResponse<String>): TaxProviderException {
        val status = response.statusCode()
        val id = config.providerId
        return when {
            status in UNAVAILABLE_4XX || status >= HTTP_SERVER_ERROR ->
                TaxProviderException.Unavailable(id, "HTTP $status")
            status >= HTTP_CLIENT_ERROR ->
                TaxProviderException.Rejected(id, "HTTP $status${errorCodes(response.body())}")
            else -> TaxProviderException.InvalidResponse(id, "unexpected HTTP $status")
        }
    }

    /**
     * The machine-readable error codes of a 4xx body, e.g. ` (ADDRESS_UNRESOLVED)`. Free-text details are dropped
     * because providers echo the customer's address in them, and this message ends up in logs.
     */
    private fun errorCodes(body: String): String {
        val codes = runCatching { VertexJson.mapper.readValue(body, ErrorResponse::class.java) }
            .getOrNull()
            ?.errors
            ?.mapNotNull { it.code?.takeIf { code -> ERROR_CODE.matches(code) } }
            .orEmpty()
        return if (codes.isEmpty()) "" else codes.joinToString(", ", prefix = " (", postfix = ")")
    }

    companion object {
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_CLIENT_ERROR = 400
        private const val HTTP_SERVER_ERROR = 500

        /** 4xx codes that say "not now" rather than "not this request". */
        private val UNAVAILABLE_4XX = setOf(401, 403, 408, 429)

        /** Error codes are short identifiers; anything else is free text and is not logged. */
        private val ERROR_CODE = Regex("[A-Za-z0-9_.-]{1,64}")

        /** A client with its own token cache and HTTP exchange. */
        fun create(config: VertexConfig, clock: Clock): SuppliesClient {
            val exchange = HttpExchange.create(config)
            return SuppliesClient(config, exchange, AccessTokenCache(config, exchange, clock))
        }
    }
}
