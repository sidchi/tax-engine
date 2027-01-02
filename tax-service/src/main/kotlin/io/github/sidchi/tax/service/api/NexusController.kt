package io.github.sidchi.tax.service.api

import io.github.sidchi.tax.service.nexus.RecordedCrossing
import io.github.sidchi.tax.service.nexus.ThresholdCrossingLog
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Read access to the nexus audit record. */
@RestController
@RequestMapping("/v1/nexus", produces = [MediaType.APPLICATION_JSON_VALUE])
@Tag(name = "Nexus", description = "Economic-nexus threshold crossings")
class NexusController(
    private val crossings: ThresholdCrossingLog,
) {
    /** Every threshold crossing recorded so far, oldest first. */
    @GetMapping("/crossings")
    @Operation(
        summary = "List threshold crossings",
        description = "Jurisdictions where committed sales reached an economic threshold without a registration.",
    )
    fun crossings(): List<ThresholdCrossingResponse> = crossings.findAll().map(ThresholdCrossingResponse::of)
}

/** One threshold crossing. */
data class ThresholdCrossingResponse(
    /** The provider's code for the jurisdiction. */
    val code: String,
    /** Its name. */
    val name: String,
    /** Tax point of the sale that crossed the threshold. */
    val asOf: LocalDate,
    /** The transaction that crossed it. */
    val transactionId: UUID,
    /** Trailing-twelve-month sales at that point. */
    val sales: String,
    /** Trailing-twelve-month transaction count at that point. */
    val transactionCount: Int,
    /** ISO 4217 code of [sales]. */
    val currency: String,
    /** When it was recorded. */
    val occurredAt: Instant,
) {
    internal companion object {
        fun of(crossing: RecordedCrossing) = ThresholdCrossingResponse(
            code = crossing.code,
            name = crossing.name,
            asOf = crossing.asOf,
            transactionId = crossing.transactionId.value,
            sales = crossing.sales.toPlainString(),
            transactionCount = crossing.transactionCount,
            currency = crossing.currency,
            occurredAt = crossing.occurredAt,
        )
    }
}
