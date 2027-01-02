package io.github.sidchi.tax.service.config

import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.nexus.EconomicThreshold
import io.github.sidchi.tax.nexus.Registration
import io.github.sidchi.tax.nexus.RegistrationTable
import io.github.sidchi.tax.nexus.ThresholdRule
import org.springframework.boot.context.properties.ConfigurationProperties
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Currency

/**
 * `tax-engine.nexus.*`: where this seller is registered and which economic thresholds apply to it.
 *
 * Rows are turned into tax-core's types, so overlapping registrations or an empty threshold fail startup with the
 * domain's message.
 */
@ConfigurationProperties("tax-engine.nexus")
data class NexusProperties(
    /** Whether quotes keep only the levies the seller has nexus for. */
    val enabled: Boolean = false,
    /** Currency of every threshold amount, and of the sales that count towards it. */
    val currency: String = "USD",
    /** Where the seller is registered. */
    val registrations: List<RegistrationRow> = emptyList(),
    /** Economic thresholds for places the seller is not (yet) registered. */
    val thresholds: List<ThresholdRow> = emptyList(),
) {
    /** One registration, in effect from [from] (inclusive) to [until] (exclusive). */
    data class RegistrationRow(
        /** ISO 3166-1 alpha-2 country. */
        val country: String,
        /** Level of government. */
        val level: JurisdictionLevel,
        /** The code the tax provider uses. */
        val code: String,
        /** Name for people. */
        val name: String,
        /** First day the seller collects. */
        val from: LocalDate,
        /** First day the seller no longer collects. */
        val until: LocalDate? = null,
    )

    /** One economic threshold; see [ThresholdRule]. */
    data class ThresholdRow(
        /** ISO 3166-1 alpha-2 country. */
        val country: String,
        /** `COUNTRY` or `STATE`. */
        val level: JurisdictionLevel,
        /** The code the tax provider uses. */
        val code: String,
        /** Name for people. */
        val name: String,
        /** Address region covered, when [code] is not `<country>-<region>`. */
        val region: String? = null,
        /** Sales that trigger nexus. */
        val salesAmount: BigDecimal? = null,
        /** Transaction count that triggers nexus. */
        val transactions: Int? = null,
        /** True when reaching the figure is enough. */
        val inclusive: Boolean = true,
    )

    /** The registrations as tax-core's table. */
    fun registrationTable(): RegistrationTable = RegistrationTable(
        registrations.map {
            Registration(Jurisdiction(CountryCode(it.country), it.level, it.code, it.name), it.from, it.until)
        },
    )

    /** The thresholds as tax-core's rules. */
    fun thresholdRules(): List<ThresholdRule> = thresholds.map { row ->
        ThresholdRule(
            jurisdiction = Jurisdiction(CountryCode(row.country), row.level, row.code, row.name),
            threshold = EconomicThreshold(
                salesAmount = row.salesAmount?.let { Money(it, Currency.getInstance(currency)) },
                transactionCount = row.transactions,
                inclusive = row.inclusive,
            ),
            region = row.region,
        )
    }
}
