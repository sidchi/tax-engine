package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ProviderId
import java.math.BigDecimal
import java.util.Currency

/**
 * Reads a provider's records from a simple CSV export:
 *
 * ```
 * transaction_id,provider_id,currency,net_tax
 * 3f1c7f0e-0d44-4b43-9b8e-6f3f6a1d2c10,rule-table,USD,12.12
 * ```
 *
 * The header is required and must match exactly; blank lines are skipped. A malformed line fails the whole parse
 * with its line number, because a half-read ledger would report false mismatches. There is no quoting: none of the
 * fields can contain a comma.
 */
public object ProviderRecordsCsv {
    private const val HEADER = "transaction_id,provider_id,currency,net_tax"
    private const val COLUMNS = 4
    private const val ID = 0
    private const val PROVIDER = 1
    private const val CURRENCY = 2
    private const val TAX = 3

    /** Parses [csv]. */
    public fun parse(csv: String): List<ProviderRecord> {
        val lines = csv.lines().withIndex().filter { it.value.isNotBlank() }
        require(lines.isNotEmpty() && lines.first().value.trim() == HEADER) { "Expected the header '$HEADER'" }
        return lines.drop(1).map { (index, line) ->
            try {
                parseLine(line)
            } catch (invalid: IllegalArgumentException) {
                throw IllegalArgumentException("Line ${index + 1}: ${invalid.message}", invalid)
            }
        }
    }

    private fun parseLine(line: String): ProviderRecord {
        val fields = line.split(',').map { it.trim() }
        require(fields.size == COLUMNS) { "Expected $COLUMNS fields but found ${fields.size}" }
        return ProviderRecord(
            transactionId = TransactionId.parse(fields[ID]),
            providerId = ProviderId(fields[PROVIDER]),
            netTax = Money(BigDecimal(fields[TAX]), Currency.getInstance(fields[CURRENCY])),
        )
    }
}
