package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import java.time.LocalDate

/**
 * What identifies a taxing authority, without its display name: two [Jurisdiction]s that differ only in `name` are
 * the same authority, so a registration or a threshold must not be missed because a provider spells it differently.
 */
internal data class JurisdictionKey(
    val country: CountryCode,
    val level: JurisdictionLevel,
    val code: String,
)

internal fun Jurisdiction.key(): JurisdictionKey = JurisdictionKey(country, level, code)

/**
 * The seller is registered to collect tax in [jurisdiction] from [effectiveFrom] (inclusive) until [effectiveUntil]
 * (exclusive), or indefinitely when [effectiveUntil] is null.
 *
 * The half-open interval is the same convention as dated rates: a registration that is replaced is written as one
 * ending on the day the next one starts, with no gap and no overlap.
 */
public data class Registration(
    /** Where the seller is registered. */
    public val jurisdiction: Jurisdiction,
    /** First day the seller collects. */
    public val effectiveFrom: LocalDate,
    /** First day the seller no longer collects, or null while the registration is open-ended. */
    public val effectiveUntil: LocalDate? = null,
) {
    init {
        require(effectiveUntil == null || effectiveUntil.isAfter(effectiveFrom)) {
            "Registration must end after it starts, but $effectiveFrom to $effectiveUntil is empty or reversed"
        }
    }

    /** True when the registration is in effect on [date]. */
    public fun covers(date: LocalDate): Boolean =
        !date.isBefore(effectiveFrom) && (effectiveUntil == null || date.isBefore(effectiveUntil))
}

/**
 * The seller's registrations, answering "is the seller registered in this jurisdiction on this date?".
 *
 * Registrations in the same jurisdiction may touch (one ends the day the next begins) but must not overlap, because
 * overlapping rows are almost always a data-entry mistake and would make the answer depend on which row won.
 */
public class RegistrationTable(
    registrations: List<Registration>,
) {
    private val byJurisdiction: Map<JurisdictionKey, List<Registration>> =
        registrations.groupBy { it.jurisdiction.key() }.mapValues { (_, rows) -> rows.sortedBy { it.effectiveFrom } }

    init {
        byJurisdiction.forEach { (key, rows) ->
            rows.zipWithNext().forEach { (earlier, later) ->
                require(earlier.effectiveUntil != null && !earlier.effectiveUntil.isAfter(later.effectiveFrom)) {
                    "Registrations for ${key.level} ${key.code} overlap: " +
                        "${earlier.effectiveFrom}..${earlier.effectiveUntil} and ${later.effectiveFrom}.."
                }
            }
        }
    }

    /** All registrations, grouped by jurisdiction and ordered by start date within each. */
    public val registrations: List<Registration> = byJurisdiction.values.flatten()

    /** True when the seller is registered in [jurisdiction] on [date]. */
    public fun isRegistered(jurisdiction: Jurisdiction, date: LocalDate): Boolean =
        byJurisdiction[jurisdiction.key()].orEmpty().any { it.covers(date) }
}
