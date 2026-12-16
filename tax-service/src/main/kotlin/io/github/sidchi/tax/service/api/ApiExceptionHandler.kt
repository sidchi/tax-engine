package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.lifecycle.LifecycleException
import io.github.sidchi.tax.provider.TaxProviderException
import org.slf4j.LoggerFactory
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler
import java.net.URI

/**
 * Maps failures to RFC 9457 problem details. Every problem has a stable `type` URN for clients to branch on; the
 * status says whether to retry (503, 409 `concurrent-update`) or to fix the request (400, 422).
 *
 * Extending [ResponseEntityExceptionHandler] makes Spring's own errors (unreadable JSON, a missing header, a
 * malformed UUID) problem details as well.
 */
@RestControllerAdvice
class ApiExceptionHandler : ResponseEntityExceptionHandler() {
    private val log = LoggerFactory.getLogger(ApiExceptionHandler::class.java)

    /** 400 for a body or key that fails validation. */
    @ExceptionHandler
    fun invalidRequest(e: InvalidRequestException): ResponseEntity<ProblemDetail> =
        problem(HttpStatus.BAD_REQUEST, "invalid-request", e.message.orEmpty())

    /** Lifecycle refusals; exhaustive over the sealed hierarchy, so a new case cannot fall through to a 500. */
    @ExceptionHandler
    fun lifecycle(e: LifecycleException): ResponseEntity<ProblemDetail> {
        val detail = e.message.orEmpty()
        return when (e) {
            is LifecycleException.NotFound -> problem(HttpStatus.NOT_FOUND, "transaction-not-found", detail)
            is LifecycleException.IllegalTransition -> problem(HttpStatus.CONFLICT, "illegal-transition", detail)
            is LifecycleException.IdempotencyConflict ->
                problem(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reused", detail)
            is LifecycleException.InvalidRefund -> problem(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-refund", detail)
        }
    }

    /** Provider failures; also exhaustive. */
    @ExceptionHandler
    fun provider(e: TaxProviderException): ResponseEntity<ProblemDetail> = when (e) {
        is TaxProviderException.Unavailable -> {
            log.warn(e.message)
            problem(HttpStatus.SERVICE_UNAVAILABLE, "provider-unavailable", "The tax provider is unavailable", true)
        }
        is TaxProviderException.InvalidResponse -> {
            log.error(e.message)
            problem(HttpStatus.BAD_GATEWAY, "provider-invalid-response", "The tax provider's answer was unusable")
        }
        is TaxProviderException.Rejected ->
            problem(HttpStatus.UNPROCESSABLE_ENTITY, "provider-rejected", e.message.orEmpty())
        is TaxProviderException.UnsupportedAddress ->
            problem(HttpStatus.UNPROCESSABLE_ENTITY, "unsupported-address", e.message.orEmpty())
        is TaxProviderException.RateNotAvailable ->
            problem(HttpStatus.UNPROCESSABLE_ENTITY, "rate-not-available", e.message.orEmpty())
    }

    /** 409 when a write kept losing the optimistic-lock race; the same request can simply be sent again. */
    @ExceptionHandler
    fun concurrentUpdate(e: OptimisticLockingFailureException): ResponseEntity<ProblemDetail> {
        log.info("Gave up after repeated concurrent updates: {}", e.message)
        return problem(HttpStatus.CONFLICT, "concurrent-update", "The transaction is being changed; retry", true)
    }

    private fun problem(
        status: HttpStatus,
        type: String,
        detail: String,
        retryable: Boolean = false,
    ): ResponseEntity<ProblemDetail> {
        val body = ProblemDetail.forStatusAndDetail(status, detail)
        body.type = URI.create("urn:tax-engine:problem:$type")
        val response = ResponseEntity.status(status)
        if (retryable) {
            response.header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
        }
        return response.body(body)
    }

    private companion object {
        const val RETRY_AFTER_SECONDS = "1"
    }
}
