package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.Money
import java.time.LocalDate

/** Synthetic jurisdictions matching the sample rule table's codes. */
object NexusFixtures {
    val washington = Jurisdiction(CountryCode.US, JurisdictionLevel.STATE, "US-WA", "Washington (sample)")
    val sampleCity = Jurisdiction(CountryCode.US, JurisdictionLevel.CITY, "US-WA-SAMPLE-CITY", "Sample City, WA")
    val california = Jurisdiction(CountryCode.US, JurisdictionLevel.STATE, "US-CA", "California (sample)")

    val jan1: LocalDate = LocalDate.of(2026, 1, 1)

    fun usd(amount: String): Money = Money.of(amount, "USD")

    fun entry(
        key: String,
        date: LocalDate,
        amount: String,
        jurisdiction: Jurisdiction = california,
        transactions: Int = 1,
    ) = SalesEntry(key, jurisdiction, date, usd(amount), transactions)
}
