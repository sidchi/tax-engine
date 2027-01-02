package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import java.time.LocalDate

/**
 * An economic threshold as configured for one seller.
 *
 * [jurisdiction] is named the way the tax provider names it, so that it matches the levies on a quote. Providers do
 * not all use the engine's codes, so a state-level rule also says which [region] of the address it covers; it can be
 * left out when the code already is `<country>-<region>`.
 */
public data class ThresholdRule(
    /** The authority, as the provider identifies it. Country or state level. */
    public val jurisdiction: Jurisdiction,
    /** What triggers the obligation. */
    public val threshold: EconomicThreshold,
    /** The address region the authority covers, for state-level rules. */
    public val region: String? = null,
) {
    init {
        require(jurisdiction.level in TRACKED_LEVELS) {
            "Thresholds are tracked per country or state, not ${jurisdiction.level} (${jurisdiction.code})"
        }
        require(
            jurisdiction.level == JurisdictionLevel.COUNTRY ||
                region != null ||
                jurisdiction.code.startsWith("${jurisdiction.country.value}-"),
        ) { "A state threshold with provider code '${jurisdiction.code}' needs a region" }
    }

    /** The same authority under the engine's destination code, which is how sales are recorded. */
    public val salesJurisdiction: Jurisdiction
        get() {
            val country = jurisdiction.country
            val state = if (jurisdiction.level == JurisdictionLevel.STATE) {
                region ?: jurisdiction.code.removePrefix("${country.value}-")
            } else {
                null
            }
            return SaleDestination(country, state).jurisdictions.last()
        }

    private companion object {
        val TRACKED_LEVELS = setOf(JurisdictionLevel.COUNTRY, JurisdictionLevel.STATE)
    }
}

/** A sale that took the seller over a threshold in a jurisdiction it is not registered in. */
public data class ThresholdCrossing(
    /** The rule that was met. */
    public val rule: ThresholdRule,
    /** The tax point of the sale that crossed it. */
    public val asOf: LocalDate,
    /** Trailing-twelve-month activity including that sale. */
    public val activity: SalesActivity,
    /** Key of the ledger entry that crossed it. */
    public val entryKey: String,
)

/**
 * A view of [ledger] that answers questions about a provider-named jurisdiction with the sales recorded under the
 * engine's destination code, as given by [rules].
 */
public class DestinationSalesLedger(
    private val ledger: SalesActivityLedger,
    rules: List<ThresholdRule>,
) : SalesActivityLedger by ledger {
    private val aliases = rules.associate { it.jurisdiction.key() to it.salesJurisdiction }

    override fun trailingTwelveMonths(jurisdiction: Jurisdiction, asOf: LocalDate): SalesActivity =
        ledger.trailingTwelveMonths(aliases[jurisdiction.key()] ?: jurisdiction, asOf)
}

/**
 * Records sales and notices when one crosses a threshold.
 *
 * Comparing the activity before and after one entry is only correct if nothing else records into the same
 * jurisdiction in between. Callers with concurrent writers must serialize them per jurisdiction in [rulesFor] order.
 */
public class ThresholdTracker(
    private val ledger: SalesActivityLedger,
    private val registrations: RegistrationTable,
    rules: List<ThresholdRule>,
) {
    private val rulesBySales = rules.associateBy { it.salesJurisdiction.key() }

    init {
        require(rulesBySales.size == rules.size) { "Only one threshold per jurisdiction is allowed" }
    }

    /** The rule that sales recorded under [jurisdiction] count towards, if any. */
    public fun rulesFor(jurisdiction: Jurisdiction): ThresholdRule? = rulesBySales[jurisdiction.key()]

    /**
     * Records [entry] and returns the crossing it caused, or null. A replayed entry, a refund or void, and a
     * jurisdiction the seller is already registered in never report one.
     */
    public fun record(entry: SalesEntry): ThresholdCrossing? {
        val rule = rulesFor(entry.jurisdiction)?.takeUnless {
            registrations.isRegistered(it.jurisdiction, entry.date)
        }
        val metBefore = rule == null || rule.isMet(entry.date)
        val isNew = ledger.record(entry)
        if (rule == null || metBefore || !isNew) return null
        val after = ledger.trailingTwelveMonths(entry.jurisdiction, entry.date)
        return if (rule.threshold.isMetBy(after)) ThresholdCrossing(rule, entry.date, after, entry.key) else null
    }

    private fun ThresholdRule.isMet(asOf: LocalDate): Boolean =
        threshold.isMetBy(ledger.trailingTwelveMonths(salesJurisdiction, asOf))
}
