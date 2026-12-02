package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.provider.TaxProviderException
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException

/**
 * One HTTP round trip with transport failures translated to [TaxProviderException.Unavailable].
 *
 * Timeouts, connection failures and interrupts all mean "no answer", which is exactly the case where the caller
 * should retry later or fall back to another provider. Status codes are left to the caller, which knows what they
 * mean for its endpoint.
 */
internal class HttpExchange(
    private val client: HttpClient,
    private val config: VertexConfig,
) {
    /** Sends [request]; [what] names the call in error messages, e.g. `token request`. */
    fun send(request: HttpRequest, what: String): HttpResponse<String> = try {
        client.send(request, HttpResponse.BodyHandlers.ofString())
    } catch (e: IOException) {
        throw TaxProviderException.Unavailable(config.providerId, "$what ${describe(e)}", e)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw TaxProviderException.Unavailable(config.providerId, "$what was interrupted", e)
    }

    private fun describe(error: IOException): String = when (error) {
        is HttpTimeoutException -> "timed out after ${config.requestTimeout}"
        else -> "failed with ${error.javaClass.simpleName}"
    }

    companion object {
        /** 2xx. */
        val SUCCESS: IntRange = 200..299

        /**
         * An exchange over a JDK client whose connect timeout matches the configured request timeout. HTTP/1.1 is
         * pinned so the client never attempts a cleartext HTTP/2 upgrade, which some proxies and stubs mishandle.
         */
        fun create(config: VertexConfig): HttpExchange = HttpExchange(
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.requestTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build(),
            config,
        )
    }
}
