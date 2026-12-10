package io.github.sidchi.tax.service.subscription

import org.springframework.dao.OptimisticLockingFailureException

/** Enough for realistic contention on one subscription, small enough to fail fast. */
private const val MAX_ATTEMPTS = 5

/** Runs [block], starting over from fresh state while another writer gets there first. */
internal fun <T> retryingOnConflict(block: () -> T): T {
    repeat(MAX_ATTEMPTS - 1) {
        try {
            return block()
        } catch (expected: OptimisticLockingFailureException) {
            // Normal under contention: the next attempt reads what the winner wrote.
        }
    }
    return block()
}
