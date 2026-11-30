package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.domain.Address

/**
 * An immutable set of [JurisdictionRule]s, at most one per jurisdiction.
 *
 * One rule per jurisdiction keeps lookups unambiguous: if two rules for the same county could both match an address,
 * which rate wins would depend on table order. Rate history and product exceptions live inside the rule instead.
 */
public class RuleTable(rules: List<JurisdictionRule>) {
    /** The rules, in the order given. */
    public val rules: List<JurisdictionRule> = rules.toList()

    init {
        val duplicates = this.rules.groupingBy { it.jurisdiction }.eachCount().filterValues { it > 1 }.keys
        require(duplicates.isEmpty()) { "Each jurisdiction may have only one rule, but these repeat: $duplicates" }
    }

    /**
     * Rules whose matcher covers [address], ordered from the broadest level of government to the narrowest (country,
     * state, county, city, district), so quotes list levies in the same order whatever order the table was written in.
     */
    public fun rulesFor(address: Address): List<JurisdictionRule> =
        rules.filter { it.appliesTo.matches(address) }.sortedBy { it.jurisdiction.level }
}
