package io.github.sidchi.tax.provider.vertex

import com.fasterxml.jackson.core.JacksonException
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.vertex.wire.TokenResponse
import io.github.sidchi.tax.provider.vertex.wire.VertexJson
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Fetches and caches an OAuth 2.0 access token with the client-credentials grant (RFC 6749, section 4.4).
 *
 * One token is shared by every request until [VertexConfig.tokenRefreshMargin] before it expires, then replaced.
 * Fetching happens under a lock, so a burst of requests on an expired token causes one token call, not one per
 * request. [invalidate] drops the token early, for when the provider rejects it before its stated expiry (revoked,
 * or the provider restarted with new signing keys).
 */
internal class AccessTokenCache(
    private val config: VertexConfig,
    private val exchange: HttpExchange,
    private val clock: Clock,
) {
    private val lock = ReentrantLock()
    private var cached: CachedToken? = null

    /** A token that is valid now, fetching a new one if needed. */
    fun current(): String = lock.withLock {
        val now = clock.instant()
        val token = cached?.takeIf { now.isBefore(it.refreshAt) } ?: fetch(now).also { cached = it }
        token.value
    }

    /** Forgets the cached token, so the next [current] fetches a new one. */
    fun invalidate(): Unit = lock.withLock { cached = null }

    private fun fetch(now: Instant): CachedToken {
        val form = mapOf(
            "grant_type" to "client_credentials",
            "client_id" to config.credentials.clientId,
            "client_secret" to config.credentials.clientSecret,
        ).entries.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val request = HttpRequest.newBuilder(config.tokenUri)
            .timeout(config.requestTimeout)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
        val response = exchange.send(request, "token request")
        if (response.statusCode() !in HttpExchange.SUCCESS) {
            // 400/401 here means the credentials are wrong or revoked: an outage from the caller's point of view.
            throw TaxProviderException.Unavailable(
                config.providerId,
                "token endpoint returned HTTP ${response.statusCode()}",
            )
        }
        val token = try {
            VertexJson.mapper.readValue(response.body(), TokenResponse::class.java)
        } catch (e: JacksonException) {
            throw TaxProviderException.Unavailable(config.providerId, "token endpoint returned an unreadable body", e)
        }
        val lifetime = Duration.ofSeconds(token.expiresIn)
        return CachedToken(token.accessToken, now + lifetime - config.tokenRefreshMargin)
    }

    private class CachedToken(val value: String, val refreshAt: Instant)
}
