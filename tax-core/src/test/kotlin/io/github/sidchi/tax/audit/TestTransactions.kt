package io.github.sidchi.tax.audit

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LineRefund
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ProviderId
import java.time.Instant

/** Synthetic transactions for the audit and reconciliation specs: one 100.00 USD line taxed 6.5% + 3.6% = 10.10. */
object TestTransactions {
    val created: Instant = Instant.parse("2026-01-15T10:00:00Z")
    val committedAt: Instant = Instant.parse("2026-01-15T11:00:00Z")
    val refundedAt: Instant = Instant.parse("2026-01-16T09:00:00Z")
    val seat = LineId("seat")

    private val state = SampleData.levy(JurisdictionLevel.STATE, "WA", "6.5")
    private val city = SampleData.levy(JurisdictionLevel.CITY, "WA-SAMPLE", "3.6")

    fun quoted(
        provider: String = "rule-table",
        estimated: Boolean = false,
        id: TransactionId = TransactionId.random(),
    ): TaxTransaction {
        val request = SampleData.request(listOf(SampleData.line("seat", "100.00")))
        val quote = QuoteCalculator.calculate(request, request.lines.associate { it.id to listOf(state, city) })
        return TaxTransaction.quoted(
            idempotencyKey = IdempotencyKey("checkout-$id"),
            fingerprint = Fingerprint.of(request),
            providerId = ProviderId(provider),
            transactionDate = request.transactionDate,
            quote = quote.copy(estimated = estimated),
            now = created,
            id = id,
        )
    }

    fun committed(provider: String = "rule-table", estimated: Boolean = false): TaxTransaction =
        quoted(provider, estimated).commit(committedAt)

    fun partialRefund(transaction: TaxTransaction, key: String = "refund-1"): TaxTransaction = transaction.refund(
        IdempotencyKey(key),
        RefundRequest.Lines(listOf(LineRefund(seat, SampleData.usd("50.00")))),
        refundedAt,
    )

    /** Seals [drafts] into one transaction's chain, in order, the way the audit log does. */
    fun chain(drafts: List<AuditEventDraft>): List<AuditEvent> {
        val events = mutableListOf<AuditEvent>()
        drafts.forEach {
            events += AuditChain.seal(it, events.size + 1, events.lastOrNull()?.hash ?: AuditChain.GENESIS)
        }
        return events
    }
}
