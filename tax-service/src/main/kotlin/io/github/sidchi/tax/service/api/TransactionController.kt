package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.support.ServletUriComponentsBuilder
import java.net.URI
import java.util.UUID

/**
 * The transaction lifecycle over HTTP. A thin adapter: it parses and validates input, calls [TransactionService] and
 * projects the result. Failures are mapped to RFC 9457 problem details by [ApiExceptionHandler].
 */
@RestController
@RequestMapping("/v1/transactions", produces = [MediaType.APPLICATION_JSON_VALUE])
@Tag(name = "Transactions", description = "Quote, commit, void and refund tax")
class TransactionController(
    private val transactions: TransactionService,
) {
    /** Quotes tax and stores the result as a new transaction. */
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Quote tax",
        description = "Creates a QUOTED transaction. Retrying with the same Idempotency-Key and body returns the " +
            "original transaction; the same key with a different body is a 422.",
    )
    fun quote(
        @RequestHeader(IDEMPOTENCY_KEY) key: String,
        @RequestBody body: QuoteRequestBody,
    ): ResponseEntity<TransactionResponse> {
        val transaction = transactions.quote(validated { IdempotencyKey(key) }, body.toDomain())
        val location: URI = ServletUriComponentsBuilder.fromCurrentRequestUri()
            .path("/{id}")
            .build(transaction.id.value)
        return ResponseEntity.created(location).body(TransactionResponse.of(transaction))
    }

    /** Reads one transaction, with its refunds. */
    @GetMapping("/{id}")
    @Operation(summary = "Get a transaction")
    fun get(@PathVariable id: UUID): TransactionResponse =
        TransactionResponse.of(transactions.find(TransactionId(id)))

    /** Commits a quoted transaction. */
    @PostMapping("/{id}/commit")
    @Operation(summary = "Commit a transaction", description = "Makes the quoted tax final. Safe to retry.")
    fun commit(@PathVariable id: UUID): TransactionResponse =
        TransactionResponse.of(transactions.commit(TransactionId(id)))

    /** Voids a transaction that has no refunds. */
    @PostMapping("/{id}/void")
    @Operation(summary = "Void a transaction", description = "The sale never happened. Safe to retry.")
    fun void(@PathVariable id: UUID): TransactionResponse =
        TransactionResponse.of(transactions.void(TransactionId(id)))

    /** Issues a full or per-line refund against a committed transaction. */
    @PostMapping("/{id}/refunds", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Refund tax",
        description = "Credits tax back from the committed quote, at the original rates. Needs its own " +
            "Idempotency-Key. Returns the transaction including the new credit.",
    )
    fun refund(
        @PathVariable id: UUID,
        @RequestHeader(IDEMPOTENCY_KEY) key: String,
        @RequestBody body: RefundRequestBody,
    ): ResponseEntity<TransactionResponse> {
        val transaction = transactions.refund(TransactionId(id), validated { IdempotencyKey(key) }, body.toDomain())
        return ResponseEntity.status(HttpStatus.CREATED).body(TransactionResponse.of(transaction))
    }

    private companion object {
        const val IDEMPOTENCY_KEY = "Idempotency-Key"
    }
}
