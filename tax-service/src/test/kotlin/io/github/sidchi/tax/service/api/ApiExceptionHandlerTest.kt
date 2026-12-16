package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProviderException
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus

/** The mappings that are awkward to provoke end to end. */
class ApiExceptionHandlerTest {
    private val handler = ApiExceptionHandler()
    private val provider = ProviderId("stub")

    @Test
    fun `an unavailable provider is a retryable 503 that does not leak the reason`() {
        val response = handler.provider(TaxProviderException.Unavailable(provider, "connect to 10.0.0.7 refused"))

        response.statusCode shouldBe HttpStatus.SERVICE_UNAVAILABLE
        response.headers.getFirst(HttpHeaders.RETRY_AFTER) shouldBe "1"
        response.body?.detail.orEmpty() shouldNotContain "10.0.0.7"
    }

    @Test
    fun `an unusable provider response is a 502 that is not marked retryable`() {
        val response = handler.provider(TaxProviderException.InvalidResponse(provider, "line 1 missing"))

        response.statusCode shouldBe HttpStatus.BAD_GATEWAY
        response.headers.getFirst(HttpHeaders.RETRY_AFTER) shouldBe null
    }

    @Test
    fun `losing the optimistic-lock race is a retryable 409`() {
        val response = handler.concurrentUpdate(OptimisticLockingFailureException("version 3"))

        response.statusCode shouldBe HttpStatus.CONFLICT
        response.headers.getFirst(HttpHeaders.RETRY_AFTER) shouldBe "1"
    }
}
