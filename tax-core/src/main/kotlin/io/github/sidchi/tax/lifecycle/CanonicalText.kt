package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.Discount
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.TaxableLine
import java.math.BigDecimal
import java.security.MessageDigest

// The encoding every fingerprint is built from. Changing any of it changes stored fingerprints, which would turn
// retries of earlier requests into idempotency conflicts, so a change here needs a new `v` field value.

/** `name=length:value;`, so no value can be crafted to look like another field. Null is `name=~;`. */
internal fun StringBuilder.appendField(name: String, value: String?) {
    append(name).append('=')
    if (value == null) append('~') else append(value.length).append(':').append(value)
    append(';')
}

/** Everything about a line that can change its tax. */
internal fun StringBuilder.appendTaxableLine(line: TaxableLine) {
    appendField("line", line.id.value)
    appendField("code", line.taxCode.value)
    appendField("price", line.unitPrice.canonical())
    appendField("qty", line.quantity.canonical())
    line.discounts.forEach { appendField("discount", it.canonical()) }
}

internal fun BigDecimal.canonical(): String = stripTrailingZeros().toPlainString()

internal fun Money.canonical(): String = "${amount.canonical()} ${currency.currencyCode}"

internal fun Discount.canonical(): String = when (this) {
    is Discount.Fixed -> "fixed:${amount.canonical()}"
    is Discount.Percentage -> "pct:${fraction.canonical()}"
}

internal fun Address.canonical(): String =
    listOf(line1, line2, city, region, postalCode, country.value).joinToString("\u001f") { it ?: "" }

/** SHA-256 of [text] as lower-case hex. */
internal fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
