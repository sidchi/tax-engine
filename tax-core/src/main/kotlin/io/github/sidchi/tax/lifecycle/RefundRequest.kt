package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money

/**
 * What to credit back on a committed [TaxTransaction].
 *
 * Refunds never re-quote: tax is recalculated from the *committed* line results (the original rates, rounding and
 * pricing mode), so a refund issued after a rate change still reverses exactly what was charged.
 */
public sealed interface RefundRequest {
    /** Everything not yet refunded, on every line. */
    public data object Full : RefundRequest

    /** Part or all of specific lines. */
    public data class Lines(
        /** The lines to credit; each line at most once. */
        public val lines: List<LineRefund>,
    ) : RefundRequest {
        init {
            require(lines.isNotEmpty()) { "A line refund needs at least one line" }
            val duplicates = lines.groupingBy { it.lineId }.eachCount().filterValues { it > 1 }.keys
            require(duplicates.isEmpty()) { "Each line can appear once per refund, but these repeat: $duplicates" }
        }
    }
}

/**
 * Credit [amount] back on one line.
 *
 * [amount] is in the same terms the line was priced in, which is what a billing system's credit note carries: for
 * tax-exclusive pricing it is the pre-tax amount (tax is credited on top), for tax-inclusive pricing it is the
 * tax-inclusive amount (tax is extracted from it). It must be positive and in whole minor units.
 */
public data class LineRefund(
    /** The line to credit. */
    public val lineId: LineId,
    /** How much of the line's price to credit. */
    public val amount: Money,
) {
    init {
        require(amount.amount.signum() > 0) { "Refund amount must be positive, but was $amount on line $lineId" }
        require(amount.isWholeMinorUnits()) {
            "Refund amount must be in whole minor units of ${amount.currency}, but was $amount on line $lineId"
        }
    }
}
