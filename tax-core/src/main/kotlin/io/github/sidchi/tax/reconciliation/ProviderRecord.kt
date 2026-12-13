package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ProviderId
import java.time.LocalDate

/**
 * What a tax provider says it has on record for one transaction: the net tax it will report, after any credits.
 *
 * The engine's own [TransactionId] is the join key, so providers must be given it as their document or reference
 * number when a transaction is committed.
 */
public data class ProviderRecord(
    /** The engine transaction this record is for. */
    public val transactionId: TransactionId,
    /** The provider holding the record. */
    public val providerId: ProviderId,
    /** The provider's net tax for the transaction: committed tax minus credits. */
    public val netTax: Money,
)

/**
 * Where the provider's records come from: an API, a downloaded report, or a test double.
 *
 * Implementations return everything the provider holds for transactions whose tax point date is [date], including
 * records the engine knows nothing about (that is what reconciliation is for).
 */
public fun interface ProviderLedger {
    /** The provider's records for [providerId] with tax point date [date]. */
    public fun records(providerId: ProviderId, date: LocalDate): List<ProviderRecord>
}
