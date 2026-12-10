package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.subscription.AddressCorrection
import io.github.sidchi.tax.subscription.ChangeRequest
import io.github.sidchi.tax.subscription.PlanChange

/**
 * A SHA-256 digest of a request's *meaning*, used to tell an idempotent retry (same key, same request) from a reused
 * key (same key, different request).
 *
 * The digest is taken over a canonical text form rather than `toString()` or a JSON body, so that it is stable
 * across versions of this code and insensitive to representation: `19.9` and `19.90` are the same price and
 * produce the same fingerprint. Everything that can change the tax is included; the street address is included too,
 * so a retry cannot silently move a sale, but only its digest is ever stored.
 */
@JvmInline
public value class Fingerprint(
    /** 64 lower-case hex characters. */
    public val hex: String,
) {
    init {
        require(HEX.matches(hex)) { "A fingerprint is 64 lower-case hex characters, but was '$hex'" }
    }

    /** The hex digest. */
    override fun toString(): String = hex

    /** Factories. */
    public companion object {
        private val HEX = Regex("[0-9a-f]{64}")

        /** Fingerprint of a quote request. */
        public fun of(request: TaxRequest): Fingerprint = Fingerprint(sha256Hex(canonical(request)))

        /** Fingerprint of a refund request. */
        public fun of(refund: RefundRequest): Fingerprint = Fingerprint(sha256Hex(canonical(refund)))

        /** Fingerprint of a subscription change. */
        public fun of(change: ChangeRequest): Fingerprint = Fingerprint(sha256Hex(canonical(change)))

        /** The canonical text the request fingerprint is taken over; exposed for tests and debugging. */
        internal fun canonical(request: TaxRequest): String = buildString {
            appendField("v", "1")
            appendField("currency", request.currency.currencyCode)
            appendField("date", request.transactionDate.toString())
            appendField("pricing", request.pricingMode.name)
            appendField("rounding", "${request.rounding.level}/${request.rounding.mode}")
            appendField("shipTo", request.shipTo?.canonical())
            appendField("billTo", request.billTo?.canonical())
            request.lines.forEach { appendTaxableLine(it) }
        }

        /** The canonical text the refund fingerprint is taken over. */
        internal fun canonical(refund: RefundRequest): String = buildString {
            appendField("v", "1")
            when (refund) {
                RefundRequest.Full -> appendField("refund", "full")
                is RefundRequest.Lines -> refund.lines.forEach {
                    appendField("line", it.lineId.value)
                    appendField("amount", it.amount.canonical())
                }
            }
        }

        /** The canonical text the change fingerprint is taken over. */
        internal fun canonical(change: ChangeRequest): String = buildString {
            val terms = change.terms
            appendField("v", "1")
            appendField("currency", terms.currency.currencyCode)
            appendField("pricing", terms.pricingMode.name)
            appendField("rounding", "${terms.rounding.level}/${terms.rounding.mode}")
            appendField("shipTo", terms.shipTo?.canonical())
            appendField("billTo", terms.billTo?.canonical())
            when (change) {
                is AddressCorrection -> appendField("correct", change.transactionId.toString())
                is PlanChange -> {
                    appendField("period", "${change.period.start}/${change.period.end}")
                    appendField("effective", change.effectiveDate.toString())
                    change.end.map { it.value }.sorted().forEach { appendField("end", it) }
                    change.start.forEach { appendTaxableLine(it) }
                }
            }
        }
    }
}
