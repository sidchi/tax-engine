package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.random.RandomGenerator

/** Waits between retries; replaced in tests so they run instantly and can see the backoff chosen. */
public fun interface Sleeper {
    /** Blocks the calling thread for [duration]. */
    public fun sleep(duration: Duration)

    /** The real thing. */
    public companion object {
        /** Sleeps with [Thread.sleep]. */
        public val THREAD: Sleeper = Sleeper { Thread.sleep(it) }
    }
}

/** Timeout and retry settings for one provider. */
public data class ResiliencePolicy(
    /** How long a single attempt may take before it is abandoned and counted as a failure. */
    public val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    /** When and how failed attempts are retried. */
    public val retry: RetryPolicy = RetryPolicy(),
) {
    init {
        require(timeout.isPositive) { "timeout must be positive, but was $timeout" }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 2L
    }
}

/**
 * A [TaxProvider] decorator that adds a per-attempt timeout, retries with backoff and a circuit breaker.
 *
 * Failures are classified by what they say about the provider, because that decides both retrying and the breaker:
 *
 * | Failure                                                        | Retried | Counts against the breaker |
 * |----------------------------------------------------------------|---------|----------------------------|
 * | [TaxProviderException.Unavailable] (incl. a timeout here)      | yes     | yes                        |
 * | [TaxProviderException.InvalidResponse]                         | no      | yes                        |
 * | Rejected, UnsupportedAddress, RateNotAvailable                 | no      | no: the provider answered  |
 * | anything else (a bug in the adapter)                           | no      | yes                        |
 *
 * A bad response is not retried, because the same request will most likely produce the same bad response, but it
 * still counts as unhealthy: a provider that keeps answering garbage trips the breaker like one that is down, and
 * the open circuit hands checkouts to the fallback instead of failing every one of them.
 *
 * When the circuit is open the call fails at once with [TaxProviderException.Unavailable] without reaching the
 * provider, and is not retried: the breaker will not close within one backoff.
 *
 * Each attempt runs on [executor] so the caller can stop waiting at the timeout; the attempt is then cancelled with
 * an interrupt, which the JDK HTTP client honors. Adapters should still set their own, shorter, transport timeouts:
 * this one is the backstop. A virtual-thread executor suits this well, since every attempt mostly waits on I/O.
 */
@Suppress("LongParameterList") // clock, sleeper and random exist for deterministic tests; production uses defaults
public class ResilientTaxProvider(
    private val delegate: TaxProvider,
    private val policy: ResiliencePolicy,
    /** The breaker guarding [delegate]; exposed so its state can be reported in health checks and metrics. */
    public val breaker: CircuitBreaker,
    private val executor: ExecutorService,
    private val clock: Clock = Clock.systemUTC(),
    private val sleeper: Sleeper = Sleeper.THREAD,
    // java.util.Random is thread-safe; it is only consulted on the retry path, so contention is not a concern.
    private val random: RandomGenerator = Random(),
) : TaxProvider {
    init {
        require(breaker.providerId == delegate.id) {
            "The breaker guards ${breaker.providerId}, but the provider is ${delegate.id}"
        }
    }

    override val id: ProviderId get() = delegate.id

    override fun quote(request: TaxRequest): TaxQuote {
        val started = clock.instant()
        var attempt = 1
        while (true) {
            val permit = breaker.acquire() ?: throw TaxProviderException.Unavailable(id, "circuit breaker is open")
            val failure = try {
                return callOnce(request, permit)
            } catch (unavailable: TaxProviderException.Unavailable) {
                unavailable
            }
            val backoff = backoffBeforeRetry(attempt, started) ?: throw failure
            sleeper.sleep(backoff)
            attempt++
        }
    }

    /** One attempt under the timeout, reported to the breaker whatever its outcome. */
    private fun callOnce(request: TaxRequest, permit: CircuitBreaker.Permit): TaxQuote {
        val outcome = runCatching { withTimeout(request) }
        val failure = outcome.exceptionOrNull()
        if (failure == null || failure.isAnswerFromHealthyProvider()) {
            breaker.onSuccess(permit)
        } else {
            breaker.onFailure(permit)
        }
        return outcome.getOrThrow()
    }

    private fun withTimeout(request: TaxRequest): TaxQuote {
        val future = executor.submit(Callable { delegate.quote(request) })
        val failure: Throwable = try {
            return future.get(policy.timeout.toNanos(), TimeUnit.NANOSECONDS)
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            TaxProviderException.Unavailable(id, "no answer within ${policy.timeout.toMillis()} ms", timeout)
        } catch (wrapped: ExecutionException) {
            wrapped.cause ?: wrapped
        } catch (interrupted: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            TaxProviderException.Unavailable(id, "interrupted while waiting for the provider", interrupted)
        }
        throw failure
    }

    /**
     * The backoff before the next attempt, or null when there should be none: attempts are used up, or the next
     * attempt, if it ran into its timeout, would end after the retry budget.
     */
    private fun backoffBeforeRetry(attempt: Int, started: Instant): Duration? {
        if (attempt >= policy.retry.maxAttempts) {
            return null
        }
        val backoff = policy.retry.backoff(attempt, random)
        val worstCaseEnd = Duration.between(started, clock.instant()).plus(backoff).plus(policy.timeout)
        return backoff.takeIf { worstCaseEnd <= policy.retry.maxElapsed }
    }

    private fun Throwable.isAnswerFromHealthyProvider(): Boolean =
        this is TaxProviderException.Rejected ||
            this is TaxProviderException.UnsupportedAddress ||
            this is TaxProviderException.RateNotAvailable
}
