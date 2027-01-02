package io.github.sidchi.tax.service.lifecycle

import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.LifecycleException
import io.github.sidchi.tax.lifecycle.RefundRequest
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.nexus.NexusAssessment
import io.github.sidchi.tax.nexus.SaleDestination
import io.github.sidchi.tax.nexus.assess
import io.github.sidchi.tax.provider.TaxProvider
import org.slf4j.LoggerFactory
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Service
import java.time.Clock

/**
 * The quote → commit → void/refund lifecycle, on top of a [TaxProvider] and a [TaxTransactionRepository].
 *
 * Two rules shape it:
 * - **The provider is called outside any database transaction.** A quote is calculated first and stored after, so
 *   a slow provider never holds a connection or a row lock. Losing an idempotency race costs one wasted quote,
 *   which has no side effects.
 * - **Every operation is safe to retry.** [quote] and [refund] deduplicate on their idempotency keys; [commit] and
 *   [void] are idempotent by nature. Concurrent writers are serialized by optimistic locking: the loser reloads and
 *   re-applies its change to the fresh state, so two concurrent refunds can never credit more than was charged.
 */
@Service
class TransactionService(
    private val provider: TaxProvider,
    private val repository: TaxTransactionRepository,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(TransactionService::class.java)

    /**
     * Quotes [request] and stores the result as a new transaction. A retry with the same [key] and request returns
     * the stored transaction without calling the provider again.
     *
     * @throws LifecycleException.IdempotencyConflict if [key] was already used for a different request.
     * @throws io.github.sidchi.tax.provider.TaxProviderException if the provider cannot quote the request.
     */
    fun quote(key: IdempotencyKey, request: TaxRequest): TaxTransaction {
        val fingerprint = Fingerprint.of(request)
        val existing = repository.findByIdempotencyKey(key)
        if (existing != null) {
            return replay(existing, key, fingerprint)
        }
        val assessed = provider.assess(request)
        val quoted = TaxTransaction.quoted(
            idempotencyKey = key,
            fingerprint = fingerprint,
            providerId = provider.id,
            transactionDate = request.transactionDate,
            quote = assessed.quote,
            now = clock.instant(),
            nexus = NexusAssessment(SaleDestination.of(request.taxAddress), assessed.decisions),
        )
        return if (repository.insert(quoted)) {
            quoted
        } else {
            // A concurrent request with the same key stored its quote first; answer with that one.
            replay(checkNotNull(repository.findByIdempotencyKey(key)), key, fingerprint)
        }
    }

    /**
     * The transaction with [id].
     *
     * @throws LifecycleException.NotFound if there is none.
     */
    fun find(id: TransactionId): TaxTransaction = repository.findById(id) ?: throw LifecycleException.NotFound(id)

    /** Commits the transaction; see [TaxTransaction.commit]. */
    fun commit(id: TransactionId): TaxTransaction = modify(id) { it.commit(clock.instant()) }

    /** Voids the transaction; see [TaxTransaction.void]. */
    fun void(id: TransactionId): TaxTransaction = modify(id) { it.void(clock.instant()) }

    /** Issues a refund, or replays the one issued with [key]; see [TaxTransaction.refund]. */
    fun refund(id: TransactionId, key: IdempotencyKey, request: RefundRequest): TaxTransaction =
        modify(id) { it.refund(key, request, clock.instant()) }

    private fun replay(existing: TaxTransaction, key: IdempotencyKey, fingerprint: Fingerprint): TaxTransaction {
        if (existing.fingerprint != fingerprint) {
            throw LifecycleException.IdempotencyConflict(key)
        }
        return existing
    }

    /** Load, apply, save; on a concurrent change, start over from the fresh state, up to [MAX_ATTEMPTS] times. */
    private fun modify(id: TransactionId, change: (TaxTransaction) -> TaxTransaction): TaxTransaction {
        var attempt = 1
        while (true) {
            try {
                val current = find(id)
                val next = change(current)
                // An idempotent replay returns the same instance: nothing to write.
                return if (next === current) current else repository.update(next)
            } catch (conflict: OptimisticLockingFailureException) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw conflict
                }
                log.debug("Tax transaction {} changed concurrently (attempt {}), retrying", id, attempt)
                attempt++
            }
        }
    }

    private companion object {
        /** Enough for realistic contention on one transaction (a few concurrent refunds), small enough to fail fast. */
        const val MAX_ATTEMPTS = 5
    }
}
