package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.service.subscription.SubscriptionChangeService
import io.github.sidchi.tax.service.subscription.SubscriptionTaxService
import io.github.sidchi.tax.subscription.BillingRequest
import io.github.sidchi.tax.subscription.ChangeId
import io.github.sidchi.tax.subscription.ChangeRequest
import io.github.sidchi.tax.subscription.InvoiceId
import io.github.sidchi.tax.subscription.SubscriptionId
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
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

private const val IDEMPOTENCY_KEY = "Idempotency-Key"

/**
 * Subscription events over HTTP. Like [TransactionController] it only parses, delegates and projects.
 *
 * The `Idempotency-Key` of a create call *is* the billing system's invoice or change id, so it must be 1 to 64
 * characters of `A-Z a-z 0-9 . _ -` and is unique per subscription.
 */
@RestController
@RequestMapping("/v1/subscriptions/{subscriptionId}", produces = [MediaType.APPLICATION_JSON_VALUE])
@Tag(name = "Subscriptions", description = "Tax for renewals, mid-cycle changes, corrections and trial conversions")
class SubscriptionController(
    private val subscriptions: SubscriptionTaxService,
    private val changes: SubscriptionChangeService,
) {
    /** Quotes the invoice for a first period or a renewal. */
    @PostMapping("/invoices", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Bill a period",
        description = "The Idempotency-Key is the invoice id. Days already billed for an item are a 409.",
    )
    fun bill(
        @PathVariable subscriptionId: String,
        @RequestHeader(IDEMPOTENCY_KEY) key: String,
        @RequestBody body: InvoiceBody,
    ): ResponseEntity<SubscriptionInvoiceResponse> =
        invoiced(body.toDomain(subscriptionId(subscriptionId), validated { InvoiceId(key) }))

    /** Quotes the first paid invoice after a trial, on a billing cycle anchored on the conversion date. */
    @PostMapping("/trial-conversion", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Convert a trial",
        description = "Bills the first period of a cycle starting on conversionDate, at that day's rates. " +
            "The Idempotency-Key is the invoice id.",
    )
    fun convertTrial(
        @PathVariable subscriptionId: String,
        @RequestHeader(IDEMPOTENCY_KEY) key: String,
        @RequestBody body: TrialConversionBody,
    ): ResponseEntity<SubscriptionInvoiceResponse> =
        invoiced(body.toDomain(subscriptionId(subscriptionId), validated { InvoiceId(key) }))

    /** Quotes a mid-cycle change of items. */
    @PostMapping("/changes", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Quote a mid-cycle change",
        description = "Charges the new items and previews credits; nothing is credited until commit. " +
            "The Idempotency-Key is the change id.",
    )
    fun quoteChange(
        @PathVariable subscriptionId: String,
        @RequestHeader(IDEMPOTENCY_KEY) key: String,
        @RequestBody body: PlanChangeBody,
    ): ResponseEntity<ChangeResponse> =
        changed(body.toDomain(subscriptionId(subscriptionId), changeId(key)))

    /** Quotes the credit and re-charge that fix a wrong address. */
    @PostMapping("/address-corrections", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Correct a wrong address",
        description = "Re-taxes an invoice at the right address as of its original tax point. Creates a change " +
            "to commit or abandon; the Idempotency-Key is its id.",
    )
    fun correctAddress(
        @PathVariable subscriptionId: String,
        @RequestHeader(IDEMPOTENCY_KEY) key: String,
        @RequestBody body: AddressCorrectionBody,
    ): ResponseEntity<ChangeResponse> =
        changed(body.toDomain(subscriptionId(subscriptionId), changeId(key)))

    /** Reads one change. */
    @GetMapping("/changes/{changeId}")
    @Operation(summary = "Get a change")
    fun getChange(@PathVariable subscriptionId: String, @PathVariable changeId: String): ChangeResponse =
        ChangeResponse.of(changes.find(subscriptionId(subscriptionId), changeId(changeId)))

    /** Commits the new charge and issues the credits. */
    @PostMapping("/changes/{changeId}/commit")
    @Operation(summary = "Commit a change", description = "Safe to retry; also finishes a half-done commit.")
    fun commit(@PathVariable subscriptionId: String, @PathVariable changeId: String): ChangeResponse =
        ChangeResponse.of(changes.commit(subscriptionId(subscriptionId), changeId(changeId)))

    /** Drops a quoted change. */
    @PostMapping("/changes/{changeId}/abandon")
    @Operation(summary = "Abandon a change", description = "Voids the new charge and credits nothing. Safe to retry.")
    fun abandon(@PathVariable subscriptionId: String, @PathVariable changeId: String): ChangeResponse =
        ChangeResponse.of(changes.abandon(subscriptionId(subscriptionId), changeId(changeId)))

    private fun invoiced(request: BillingRequest): ResponseEntity<SubscriptionInvoiceResponse> {
        val transaction = subscriptions.bill(request)
        val location = ServletUriComponentsBuilder.fromCurrentContextPath()
            .path("/v1/transactions/{id}")
            .build(transaction.id.value)
        val period = ServicePeriodBody.of(request.period)
        return ResponseEntity.created(location)
            .body(SubscriptionInvoiceResponse(period, TransactionResponse.of(transaction)))
    }

    private fun changed(request: ChangeRequest): ResponseEntity<ChangeResponse> {
        val quote = subscriptions.quote(request)
        // Both creating endpoints share one collection of changes, whatever path the request came in on.
        val location = ServletUriComponentsBuilder.fromCurrentContextPath()
            .path("/v1/subscriptions/{subscriptionId}/changes/{changeId}")
            .build(request.subscriptionId.value, request.changeId.value)
        return ResponseEntity.created(location).body(ChangeResponse.of(quote))
    }

    private fun subscriptionId(value: String) = validated { SubscriptionId(value) }

    private fun changeId(value: String) = validated { ChangeId(value) }
}
