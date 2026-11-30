package io.github.sidchi.tax.golden

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.JurisdictionTax
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.kotest.matchers.shouldBe
import java.io.File
import java.math.RoundingMode

/**
 * Golden-file assertions: compare rendered output with a reviewed file under `src/test/resources/golden`.
 *
 * Run `./gradlew :tax-core:test -PupdateGolden` to rewrite the files from the current output, then review the diff
 * like any other code change: a changed golden file is a changed tax result.
 */
object Golden {
    private val update = System.getProperty("golden.update") == "true"
    private val sourceDir = System.getProperty("golden.dir")

    fun verify(name: String, actual: String) {
        if (update) {
            val file = File(checkNotNull(sourceDir) { "golden.dir is not set; run through Gradle" }, name)
            file.parentFile.mkdirs()
            file.writeText(actual)
            return
        }
        val expected = Golden::class.java.getResource("/golden/$name")?.readText()
            ?: error("Missing golden file golden/$name; run ./gradlew :tax-core:test -PupdateGolden. Actual:\n$actual")
        actual shouldBe expected
    }
}

/** A stable, human-readable rendering of a quote, one fact per line, so golden diffs read like a tax receipt. */
object QuoteRenderer {
    fun render(name: String, request: TaxRequest, quote: TaxQuote): String = buildString {
        appendLine("case: $name")
        appendLine("date: ${request.transactionDate}, tax address: ${location(request.taxAddress)}")
        appendLine(
            "currency: ${quote.currency.currencyCode}, pricing: ${quote.pricingMode}, " +
                "rounding: ${quote.rounding.level} ${quote.rounding.mode}",
        )
        request.lines.zip(quote.lines).forEach { (line, result) ->
            appendLine(
                "line ${result.lineId} ${line.taxCode}: taxable ${format(result.taxableAmount)}, " +
                    "tax ${format(result.tax)}, total ${format(result.total)}",
            )
            if (result.jurisdictions.isEmpty()) appendLine("  not taxable")
            result.jurisdictions.forEach { appendLine("  ${levy(it)}") }
        }
        appendLine("jurisdictions:")
        if (quote.jurisdictions.isEmpty()) appendLine("  none")
        quote.jurisdictions.forEach { appendLine("  ${levy(it)}") }
        appendLine(
            "totals: subtotal ${format(quote.subtotal)}, tax ${format(quote.totalTax)}, " +
                "grand total ${format(quote.grandTotal)}",
        )
    }

    private fun levy(tax: JurisdictionTax): String {
        val jurisdiction = tax.levy.jurisdiction
        return "${jurisdiction.level} ${jurisdiction.code} ${tax.levy.rate}: " +
            "tax ${format(tax.tax)} on ${format(tax.taxableAmount)}"
    }

    private fun location(address: Address) =
        listOfNotNull(address.country.value, address.region, address.postalCode).joinToString(" ")

    /** Exactly the currency's minor units; throws if an amount in a quote was left unrounded. */
    private fun format(money: Money) = money.amount.setScale(money.minorUnits, RoundingMode.UNNECESSARY).toPlainString()
}
