package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.lifecycle.LifecycleException
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.subscription.SubscriptionException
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

    /** Subscription refusals; also exhaustive. 409 means the ledger's state is in the way, 422 the request itself. */
    @ExceptionHandler
    fun subscription(e: SubscriptionException): ResponseEntity<ProblemDetail> {
        val (status, type) = when (e) {
            is SubscriptionException.AlreadyBilled -> HttpStatus.CONFLICT to "already-billed"
            is SubscriptionException.PendingCharge -> HttpStatus.CONFLICT to "pending-charge"
            is SubscriptionException.BilledAhead -> HttpStatus.CONFLICT to "billed-ahead"
            is SubscriptionException.ChangeInProgress -> HttpStatus.CONFLICT to "change-in-progress"
            is SubscriptionException.ChangeClosed -> HttpStatus.CONFLICT to "change-closed"
            is SubscriptionException.NotBilled -> HttpStatus.UNPROCESSABLE_ENTITY to "not-billed"
            is SubscriptionException.NothingToCorrect -> HttpStatus.UNPROCESSABLE_ENTITY to "nothing-to-correct"
            is SubscriptionException.Mismatch -> HttpStatus.UNPROCESSABLE_ENTITY to "billing-mismatch"
            // A change id is the change's idempotency key, so reusing one reads the same as for transactions.
            is SubscriptionException.ChangeConflict -> HttpStatus.UNPROCESSABLE_ENTITY to "idempotency-key-reused"
            is SubscriptionException.ChangeNotFound -> HttpStatus.NOT_FOUND to "change-not-found"
        }
        return problem(status, type, e.message.orEmpty())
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
