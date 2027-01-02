package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.sum
import io.github.sidchi.tax.nexus.NexusAssessment
import io.github.sidchi.tax.provider.ProviderId
import java.time.Instant
import java.time.LocalDate

/**
 * One credit issued against a committed transaction.
 *
 * [credit] holds the amounts reversed, as positive numbers, in the same shape as a quote: per line, per
 * jurisdiction, and summarized per jurisdiction and rate. That is exactly what a credit memo reports.
 */
public data class TaxRefund(
    /** 1 for the first refund on a transaction, 2 for the second, and so on. */
    public val sequence: Int,
    /** The key the refund was requested with; unique within its transaction. */
    public val idempotencyKey: IdempotencyKey,
    /** Fingerprint of the [RefundRequest], to detect a key reused for a different refund. */
    public val fingerprint: Fingerprint,
    /** The amounts credited. */
    public val credit: TaxQuote,
    /** When the refund was issued. */
    public val createdAt: Instant,
) {
    init {
        require(sequence >= 1) { "Refund sequence starts at 1, but was $sequence" }
    }
}

/**
 * The aggregate that carries a tax calculation through quote → commit → void/refund.
 *
 * It is immutable: every operation returns the next state and leaves persistence (and the optimistic-lock
 * [version]) to the caller. Every operation is also safe to retry. [commit] and [void] are naturally idempotent
 * (committing a committed transaction changes nothing), and [refund] deduplicates on its idempotency key, because
 * two refunds of the same amount can both be legitimate.
 *
 * The committed [quote] is never recalculated. Committing records exactly the tax the customer was shown, and
 * refunds are computed from it (see [RefundCalculator]), so later rate changes cannot alter tax already charged.
 */
public data class TaxTransaction(
    /** Identity. */
    public val id: TransactionId,
    /** The key the quote was created with; unique across transactions. */
    public val idempotencyKey: IdempotencyKey,
    /** Fingerprint of the original [io.github.sidchi.tax.domain.TaxRequest]. */
    public val fingerprint: Fingerprint,
    /** The provider that calculated [quote]. */
    public val providerId: ProviderId,
    /** The tax point date the quote was calculated for. */
    public val transactionDate: LocalDate,
    /** The calculated tax. */
    public val quote: TaxQuote,
    /** Where the transaction is in its life. */
    public val status: TransactionStatus,
    /** Credits issued so far, in order. */
    public val refunds: List<TaxRefund> = emptyList(),
    /** Optimistic-lock version as last read from storage; 0 for a transaction not yet saved. */
    public val version: Long = 0,
    /** When the quote was created. */
    public val createdAt: Instant,
    /** When the status last changed. */
    public val updatedAt: Instant = createdAt,
    /** Destination and nexus decisions from the quote; null for transactions stored before they were kept. */
    public val nexus: NexusAssessment? = null,
) {
    init {
        require(version >= 0) { "Version must not be negative, but was $version" }
        require(refunds.map { it.sequence } == (1..refunds.size).toList()) {
            "Refund sequences must be 1..${refunds.size} in order, but were ${refunds.map { it.sequence }}"
        }
        require(refunds.map { it.idempotencyKey }.toSet().size == refunds.size) {
            "Refund idempotency keys must be unique within a transaction"
        }
        require(refunds.isEmpty() || status in REFUNDED_STATES) {
            "A $status transaction cannot carry refunds"
        }
        refunds.forEach {
            require(it.credit.currency == quote.currency && it.credit.pricingMode == quote.pricingMode) {
                "Refund ${it.sequence} does not match the transaction's currency and pricing mode"
            }
        }
    }

    /** Tax credited back by all refunds so far. */
    public val refundedTax: Money get() = refunds.map { it.credit.totalTax }.sum(quote.currency)

    /** Tax still owed: what was committed minus what was refunded; zero when not committed. */
    public val netTax: Money
        get() = if (status.isCommitted) quote.totalTax - refundedTax else Money.zero(quote.currency)

    /** The refund issued with [key], if any. */
    public fun refund(key: IdempotencyKey): TaxRefund? = refunds.firstOrNull { it.idempotencyKey == key }

    /**
     * How much of [lineId]'s price can still be refunded, in the terms the line was priced in (pre-tax for
     * tax-exclusive pricing, tax-inclusive otherwise); null for an unknown line.
     */
    public fun refundableAmount(lineId: LineId): Money? {
        val line = quote.line(lineId) ?: return null
        val credited = refunds.mapNotNull { it.credit.line(lineId) }
        return when (quote.pricingMode) {
            PricingMode.TAX_EXCLUSIVE -> line.taxableAmount - credited.map { it.taxableAmount }.sum(quote.currency)
            PricingMode.TAX_INCLUSIVE -> line.total - credited.map { it.total }.sum(quote.currency)
        }
    }

    /**
     * Makes the quote final: the customer paid and the tax is now reportable. Replaying a commit on a transaction
     * that is already committed (or refunded since) returns it unchanged.
     *
     * @throws LifecycleException.IllegalTransition if the transaction was voided.
     */
    public fun commit(now: Instant): TaxTransaction = when {
        status.isCommitted -> this
        else -> transition(TransactionStatus.COMMITTED, "commit", now)
    }

    /**
     * Cancels the transaction so nothing is reported: an abandoned quote, or a commit whose payment failed. Replaying
     * a void returns the transaction unchanged.
     *
     * @throws LifecycleException.IllegalTransition once refunds exist; credit the rest with a refund instead.
     */
    public fun void(now: Instant): TaxTransaction = when (status) {
        TransactionStatus.VOIDED -> this
        else -> transition(TransactionStatus.VOIDED, "void", now)
    }

    /**
     * Credits tax back for [request], recalculated from the committed quote. Replaying the same [key] with the same
     * request returns the transaction unchanged.
     *
     * @throws LifecycleException.IdempotencyConflict if [key] was used for a different refund.
     * @throws LifecycleException.IllegalTransition if the transaction is not committed, or fully refunded.
     * @throws LifecycleException.InvalidRefund for an unknown line, a wrong currency or more than is refundable.
     */
    public fun refund(key: IdempotencyKey, request: RefundRequest, now: Instant): TaxTransaction {
        val fingerprint = Fingerprint.of(request)
        val previous = refund(key)
        if (previous != null) {
            if (previous.fingerprint != fingerprint) throw LifecycleException.IdempotencyConflict(key)
            return this
        }
        if (!status.canTransitionTo(TransactionStatus.PARTIALLY_REFUNDED)) {
            throw LifecycleException.IllegalTransition(id, status, "refund")
        }
        val credit = RefundCalculator.credit(this, request)
        val issued = TaxRefund(refunds.size + 1, key, fingerprint, credit, now)
        val partial = copy(refunds = refunds + issued, status = TransactionStatus.PARTIALLY_REFUNDED, updatedAt = now)
        val fullyRefunded = quote.lines.all { partial.refundableAmount(it.lineId)?.isZero == true }
        return if (fullyRefunded) partial.copy(status = TransactionStatus.REFUNDED) else partial
    }

    private fun transition(next: TransactionStatus, action: String, now: Instant): TaxTransaction {
        if (!status.canTransitionTo(next)) {
            throw LifecycleException.IllegalTransition(id, status, action)
        }
        return copy(status = next, updatedAt = now)
    }

    /** Factories. */
    public companion object {
        private val REFUNDED_STATES = setOf(TransactionStatus.PARTIALLY_REFUNDED, TransactionStatus.REFUNDED)

        /** A new, unsaved transaction in [TransactionStatus.QUOTED]. */
        @Suppress("LongParameterList") // mirrors the aggregate's identity fields; always called with named arguments
        public fun quoted(
            idempotencyKey: IdempotencyKey,
            fingerprint: Fingerprint,
            providerId: ProviderId,
            transactionDate: LocalDate,
            quote: TaxQuote,
            now: Instant,
            id: TransactionId = TransactionId.random(),
            nexus: NexusAssessment? = null,
        ): TaxTransaction = TaxTransaction(
            id = id,
            idempotencyKey = idempotencyKey,
            fingerprint = fingerprint,
            providerId = providerId,
            transactionDate = transactionDate,
            quote = quote,
            status = TransactionStatus.QUOTED,
            createdAt = now,
            nexus = nexus,
        )
    }
}
