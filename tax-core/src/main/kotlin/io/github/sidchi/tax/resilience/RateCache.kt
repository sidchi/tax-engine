package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.JurisdictionRate
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.provider.ProviderId
import java.time.Instant
import java.time.LocalDate
import java.util.Locale

/**
 * What a cached rate is keyed by: where the tax is sourced and what is sold. Build keys with [of], which normalizes
 * the address fields so `Seattle`, `seattle ` and `SEATTLE` share an entry.
 *
 * The city is part of the key, not just the postal code, because local rates follow city limits and a ZIP code can
 * straddle them. A narrower key means more cache misses during an outage, but a miss fails closed, while a key that
 * is too broad would quietly apply one city's rate to its neighbor. Street lines are deliberately left out: they
 * rarely change the rate, and leaving them out keeps personal data out of the cache.
 */
public data class RateKey(
    /** Country of the tax address. */
    public val country: CountryCode,
    /** Region (state, province), upper-cased; null where the country has none. */
    public val region: String?,
    /** Postal code, upper-cased without spaces; null where the country has none. */
    public val postalCode: String?,
    /** City, trimmed and lower-cased. */
    public val city: String,
    /** The product sold. */
    public val taxCode: ProductTaxCode,
) {
    /** Factories. */
    public companion object {
        /** The key for selling [taxCode] to [address]. */
        public fun of(address: Address, taxCode: ProductTaxCode): RateKey = RateKey(
            country = address.country,
            region = address.region?.trim()?.uppercase(Locale.ROOT),
            postalCode = address.postalCode?.replace(" ", "")?.uppercase(Locale.ROOT),
            city = address.city.trim().lowercase(Locale.ROOT),
            taxCode = taxCode,
        )
    }
}

/**
 * The levies a provider applied for one [RateKey], as observed in one of its answers.
 *
 * An empty [levies] list is a real observation (the product was exempt there), not a missing one.
 */
public data class RateSnapshot(
    /** The jurisdictions and rates the provider applied. */
    public val levies: List<JurisdictionRate>,
    /** The provider that answered. */
    public val providerId: ProviderId,
    /** The tax point date of the answer: the date the rates were in effect on. */
    public val transactionDate: LocalDate,
    /** When the answer was received. */
    public val observedAt: Instant,
)

/**
 * Rates learned from successful provider answers, used to estimate tax while the provider is unavailable.
 *
 * Implementations must be thread-safe. Losing entries is always safe (the fallback then fails closed), so a cache may
 * evict whatever it likes.
 */
public interface RateCache {
    /** Stores [snapshot] for [key], replacing any older one. */
    public fun put(key: RateKey, snapshot: RateSnapshot)

    /** The latest snapshot for [key], or null. */
    public fun get(key: RateKey): RateSnapshot?
}

/** A bounded, in-process [RateCache] that evicts the least recently used key once it holds [maxEntries]. */
public class InMemoryRateCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : RateCache {
    init {
        require(maxEntries >= 1) { "maxEntries must be at least 1, but was $maxEntries" }
    }

    // Access order makes the LinkedHashMap an LRU; every access mutates it, so all access is synchronized.
    private val entries = object : LinkedHashMap<RateKey, RateSnapshot>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RateKey, RateSnapshot>?): Boolean =
            size > maxEntries
    }

    override fun put(key: RateKey, snapshot: RateSnapshot) {
        synchronized(entries) { entries[key] = snapshot }
    }

    override fun get(key: RateKey): RateSnapshot? = synchronized(entries) { entries[key] }

    /** How many keys are cached. */
    public val size: Int get() = synchronized(entries) { entries.size }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 10_000
        const val INITIAL_CAPACITY = 256
        const val LOAD_FACTOR = 0.75f
    }
}
