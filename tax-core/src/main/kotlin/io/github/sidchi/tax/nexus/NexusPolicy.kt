package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.domain.Jurisdiction
import java.time.LocalDate

/** Whether the seller must collect in a jurisdiction, and why or why not. */
public enum class Obligation(
    /** True when tax levied by the jurisdiction belongs on the invoice. */
    public val collects: Boolean,
) {
    /** The seller is registered there. */
    REGISTERED(true),

    /** Not registered, but sales have reached the economic threshold, so the seller must collect. */
    THRESHOLD_EXCEEDED(true),

    /** Not registered, and the jurisdiction has no threshold the seller could have met. */
    NOT_REGISTERED(false),

    /** Not registered, and sales are still below the jurisdiction's economic threshold. */
    BELOW_THRESHOLD(false),
}

/** The answer to "must the seller collect in [jurisdiction]?", with the reason kept for support and audit. */
public data class NexusDecision(
    /** The jurisdiction asked about. */
    public val jurisdiction: Jurisdiction,
    /** The decision and its reason. */
    public val obligation: Obligation,
) {
    /** True when the jurisdiction's tax belongs on the invoice. */
    public val collects: Boolean get() = obligation.collects
}

/**
 * Decides whether the seller has an obligation to collect tax in a jurisdiction on a given date.
 *
 * One policy describes one seller (legal entity); a platform with several sellers keeps one policy per seller.
 */
public interface NexusPolicy {
    /** The seller's obligation in [jurisdiction] for a sale whose tax point is [on]. */
    public fun decide(jurisdiction: Jurisdiction, on: LocalDate): NexusDecision
}

/**
 * Nexus from registrations plus economic thresholds.
 *
 * 1. A registration in effect on the date means [Obligation.REGISTERED]; the ledger is not consulted.
 * 2. Otherwise, a threshold for the jurisdiction is tested against the trailing-twelve-month activity in [ledger]:
 *    [Obligation.THRESHOLD_EXCEEDED] when met, [Obligation.BELOW_THRESHOLD] when not.
 * 3. Otherwise [Obligation.NOT_REGISTERED].
 *
 * Unknown jurisdictions fall through to "not registered" on purpose: the policy is an explicit statement of where
 * the seller collects, and a missing row is a decision someone should be able to see in the registration table.
 * Crossing a threshold is treated as an obligation from the next sale on; real jurisdictions give a grace period to
 * register, which a registration row with a future start date would not model, so tune the table, not this class.
 */
public class RegistrationNexusPolicy(
    private val registrations: RegistrationTable,
    thresholds: Map<Jurisdiction, EconomicThreshold>,
    private val ledger: SalesActivityLedger,
) : NexusPolicy {
    private val thresholdsByKey: Map<JurisdictionKey, EconomicThreshold> =
        thresholds.mapKeys { (jurisdiction, _) -> jurisdiction.key() }

    override fun decide(jurisdiction: Jurisdiction, on: LocalDate): NexusDecision {
        val obligation = if (registrations.isRegistered(jurisdiction, on)) {
            Obligation.REGISTERED
        } else {
            unregistered(jurisdiction, on)
        }
        return NexusDecision(jurisdiction, obligation)
    }

    private fun unregistered(jurisdiction: Jurisdiction, on: LocalDate): Obligation {
        val threshold = thresholdsByKey[jurisdiction.key()] ?: return Obligation.NOT_REGISTERED
        val activity = ledger.trailingTwelveMonths(jurisdiction, on)
        return if (threshold.isMetBy(activity)) Obligation.THRESHOLD_EXCEEDED else Obligation.BELOW_THRESHOLD
    }
}
