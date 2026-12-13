package io.github.sidchi.tax.service.lifecycle

import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import java.time.LocalDate

/**
 * Storage for [TaxTransaction]s.
 *
 * Writes are guarded rather than blind: [insert] refuses a second transaction for the same idempotency key, and
 * [update] applies only if nobody else has changed the transaction since it was read (optimistic locking on
 * [TaxTransaction.version]). Callers resolve both by reloading, so no lock is ever held across a provider call.
 */
interface TaxTransactionRepository {
    /** The transaction with [id], or null. */
    fun findById(id: TransactionId): TaxTransaction?

    /** The transaction created with [key], or null. */
    fun findByIdempotencyKey(key: IdempotencyKey): TaxTransaction?

    /**
     * Every transaction whose tax point date is [date] and that counts as charged (committed, or refunded since),
     * oldest first. This is what a daily reconciliation compares with the provider's records.
     */
    fun findCommittedByTransactionDate(date: LocalDate): List<TaxTransaction>

    /**
     * Stores a new transaction. Returns false, and stores nothing, if a transaction with the same idempotency key
     * already exists (for example a concurrent retry of the same checkout).
     */
    fun insert(transaction: TaxTransaction): Boolean

    /**
     * Stores [transaction]'s new status and appends any refunds that are not stored yet, if the stored version still
     * equals [TaxTransaction.version]. Returns the transaction with its new version.
     *
     * @throws org.springframework.dao.OptimisticLockingFailureException if it was changed concurrently.
     */
    fun update(transaction: TaxTransaction): TaxTransaction
}
