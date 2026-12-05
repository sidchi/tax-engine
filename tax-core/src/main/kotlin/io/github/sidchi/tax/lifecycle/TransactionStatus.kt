package io.github.sidchi.tax.lifecycle

/**
 * Where a [TaxTransaction] is in its life.
 *
 * ```
 *            commit                 refund (part)            refund (rest)
 *   QUOTED ─────────► COMMITTED ─────────────► PARTIALLY_REFUNDED ─────────► REFUNDED
 *     │                   │  └───────────────── refund (all) ───────────────────▲
 *     │ void              │ void
 *     ▼                   ▼
 *   VOIDED ◄──────────────┘
 * ```
 *
 * A *void* says the sale never happened (an abandoned checkout, or a payment that failed before the period was
 * filed), so nothing is reported. A *refund* is a credit against a sale that did happen, so the original tax stays
 * reported and the credit is reported next to it. That is why a transaction with refunds can no longer be voided.
 */
public enum class TransactionStatus {
    /** Calculated and stored, nothing reported yet. Can be committed or voided. */
    QUOTED,

    /** Final: the tax was charged and is reportable. Can be voided or refunded. */
    COMMITTED,

    /** Some, but not all, of the committed tax has been credited back. Can be refunded further. */
    PARTIALLY_REFUNDED,

    /** All committed tax has been credited back. Terminal. */
    REFUNDED,

    /** Cancelled; nothing is reportable. Terminal. */
    VOIDED,
    ;

    /** True when no further transition is possible. */
    public val isTerminal: Boolean get() = this == REFUNDED || this == VOIDED

    /** True when tax on this transaction counts as charged (and is therefore reportable). */
    public val isCommitted: Boolean get() = this == COMMITTED || this == PARTIALLY_REFUNDED || this == REFUNDED

    /** Whether the state machine allows moving from this status to [next]. */
    public fun canTransitionTo(next: TransactionStatus): Boolean = next in allowedNext()

    private fun allowedNext(): Set<TransactionStatus> = when (this) {
        QUOTED -> setOf(COMMITTED, VOIDED)
        COMMITTED -> setOf(VOIDED, PARTIALLY_REFUNDED, REFUNDED)
        PARTIALLY_REFUNDED -> setOf(PARTIALLY_REFUNDED, REFUNDED)
        REFUNDED, VOIDED -> emptySet()
    }
}
