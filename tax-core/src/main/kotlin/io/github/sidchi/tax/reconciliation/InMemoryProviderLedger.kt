package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.provider.ProviderId
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A [ProviderLedger] held in memory: for tests, demos, and loading a downloaded report (see [ProviderRecordsCsv]). */
public class InMemoryProviderLedger : ProviderLedger {
    private val byDate = ConcurrentHashMap<LocalDate, CopyOnWriteArrayList<ProviderRecord>>()

    /** Adds [record] to the ledger for tax point date [date]. */
    public fun add(date: LocalDate, record: ProviderRecord) {
        byDate.computeIfAbsent(date) { CopyOnWriteArrayList() }.add(record)
    }

    /** Adds all of [records] for tax point date [date]. */
    public fun addAll(date: LocalDate, records: Iterable<ProviderRecord>) {
        records.forEach { add(date, it) }
    }

    override fun records(providerId: ProviderId, date: LocalDate): List<ProviderRecord> =
        byDate[date].orEmpty().filter { it.providerId == providerId }
}
