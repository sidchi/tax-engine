package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.Discount
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.TaxRequest
import java.math.BigDecimal
import java.security.MessageDigest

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
        public fun of(request: TaxRequest): Fingerprint = digest(canonical(request))

        /** Fingerprint of a refund request. */
        public fun of(refund: RefundRequest): Fingerprint = digest(canonical(refund))

        /** The canonical text the request fingerprint is taken over; exposed for tests and debugging. */
        internal fun canonical(request: TaxRequest): String = buildString {
            appendField("v", "1")
            appendField("currency", request.currency.currencyCode)
            appendField("date", request.transactionDate.toString())
            appendField("pricing", request.pricingMode.name)
            appendField("rounding", "${request.rounding.level}/${request.rounding.mode}")
            appendField("shipTo", request.shipTo?.canonical())
            appendField("billTo", request.billTo?.canonical())
            request.lines.forEach { line ->
                appendField("line", line.id.value)
                appendField("code", line.taxCode.value)
                appendField("price", line.unitPrice.canonical())
                appendField("qty", line.quantity.canonical())
                line.discounts.forEach { appendField("discount", it.canonical()) }
            }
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

        private fun digest(text: String): Fingerprint {
            val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return Fingerprint(bytes.joinToString("") { "%02x".format(it) })
        }

        /** `name=length:value;`, so no value can be crafted to look like another field. Null is `name=~;`. */
        private fun StringBuilder.appendField(name: String, value: String?) {
            append(name).append('=')
            if (value == null) append('~') else append(value.length).append(':').append(value)
            append(';')
        }

        private fun BigDecimal.canonical(): String = stripTrailingZeros().toPlainString()

        private fun Money.canonical(): String = "${amount.canonical()} ${currency.currencyCode}"

        private fun Discount.canonical(): String = when (this) {
            is Discount.Fixed -> "fixed:${amount.canonical()}"
            is Discount.Percentage -> "pct:${fraction.canonical()}"
        }

        private fun Address.canonical(): String =
            listOf(line1, line2, city, region, postalCode, country.value).joinToString("\u001f") { it ?: "" }
    }
}
