package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.provider.ProviderId
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** The state of a [CircuitBreaker]. */
public enum class CircuitState {
    /** Calls flow; outcomes are counted in the sliding window. */
    CLOSED,

    /** Calls are refused without reaching the provider until the open period has passed. */
    OPEN,

    /** A few trial calls are let through; they decide between [CLOSED] and [OPEN]. */
    HALF_OPEN,
}

/** Settings of a [CircuitBreaker]. */
public data class CircuitBreakerConfig(
    /** How many of the most recent call outcomes the failure rate is computed over. */
    public val slidingWindowSize: Int = DEFAULT_WINDOW,
    /** Fewest outcomes in the window before the failure rate is acted on, so two early failures do not trip it. */
    public val minimumCalls: Int = DEFAULT_MINIMUM_CALLS,
    /** Failure rate, above 0 and at most 1, at or above which the circuit opens. */
    public val failureRateThreshold: Double = DEFAULT_FAILURE_RATE,
    /** How long the circuit stays open before trial calls are allowed. */
    public val openDuration: Duration = Duration.ofSeconds(DEFAULT_OPEN_SECONDS),
    /** Trial calls in the half-open state; all of them must succeed to close the circuit again. */
    public val halfOpenTrialCalls: Int = DEFAULT_TRIAL_CALLS,
) {
    init {
        require(slidingWindowSize >= 1) { "slidingWindowSize must be at least 1, but was $slidingWindowSize" }
        require(minimumCalls in 1..slidingWindowSize) {
            "minimumCalls must be between 1 and slidingWindowSize ($slidingWindowSize), but was $minimumCalls"
        }
        require(failureRateThreshold > 0.0 && failureRateThreshold <= 1.0) {
            "failureRateThreshold must be in (0, 1], but was $failureRateThreshold"
        }
        require(openDuration.isPositive) { "openDuration must be positive, but was $openDuration" }
        require(halfOpenTrialCalls >= 1) { "halfOpenTrialCalls must be at least 1, but was $halfOpenTrialCalls" }
    }

    private companion object {
        const val DEFAULT_WINDOW = 20
        const val DEFAULT_MINIMUM_CALLS = 10
        const val DEFAULT_FAILURE_RATE = 0.5
        const val DEFAULT_OPEN_SECONDS = 30L
        const val DEFAULT_TRIAL_CALLS = 3
    }
}

/** A state change of the circuit breaker for [providerId], for logs and metrics. */
public data class CircuitTransition(
    /** The provider the breaker protects. */
    public val providerId: ProviderId,
    /** State before the change. */
    public val from: CircuitState,
    /** State after the change. */
    public val to: CircuitState,
    /** When it changed. */
    public val at: Instant,
)

/**
 * A count-based circuit breaker for one provider.
 *
 * While [CircuitState.CLOSED] it records the outcome of the last [CircuitBreakerConfig.slidingWindowSize] calls and
 * opens once at least [CircuitBreakerConfig.minimumCalls] are recorded and the share of failures reaches
 * [CircuitBreakerConfig.failureRateThreshold]. While open it refuses calls, which fail fast and go straight to the
 * fallback instead of each waiting out a timeout against a provider that is down. After
 * [CircuitBreakerConfig.openDuration] it lets [CircuitBreakerConfig.halfOpenTrialCalls] calls through: if all
 * succeed it closes with an empty window, and the first failure opens it again.
 *
 * Usage: [acquire] a [Permit] before each call (null means refused), then report the outcome with [onSuccess] or
 * [onFailure]. Permits are tied to the state they were issued in, so the outcome of a slow call that started before
 * the circuit opened cannot close it again, or count as a trial call it never was.
 *
 * Thread-safe. [onTransition] is called after the state has changed, outside the breaker's lock.
 */
public class CircuitBreaker(
    /** The provider this breaker protects. */
    public val providerId: ProviderId,
    private val config: CircuitBreakerConfig,
    private val clock: Clock,
    private val onTransition: (CircuitTransition) -> Unit = {},
) {
    /** Proof that a call was admitted, tied to the state it was admitted in. */
    public class Permit internal constructor(internal val generation: Long)

    private val lock = Any()
    private var current = CircuitState.CLOSED

    // Bumped on every transition; outcomes of permits from an older generation are ignored.
    private var generation = 0L
    private var openedAt: Instant = Instant.EPOCH
    private var trialPermitsLeft = 0
    private var trialSuccesses = 0

    // Ring buffer of the latest outcomes in the closed state; true is a failure.
    private val window = BooleanArray(config.slidingWindowSize)
    private var recorded = 0
    private var next = 0
    private var failures = 0

    // Transitions are collected under the lock and published after it is released.
    private val pending = ArrayList<CircuitTransition>()

    /** The current state, moving from open to half-open if the open period has passed. */
    public val state: CircuitState
        get() = guarded {
            advance()
            current
        }

    /** Admits a call and returns its permit, or returns null if the circuit is open or has no trial calls left. */
    public fun acquire(): Permit? = guarded {
        advance()
        when (current) {
            CircuitState.CLOSED -> Permit(generation)
            CircuitState.OPEN -> null
            CircuitState.HALF_OPEN -> if (trialPermitsLeft > 0) {
                trialPermitsLeft--
                Permit(generation)
            } else {
                null
            }
        }
    }

    /** Reports that the call admitted with [permit] got a usable answer from the provider. */
    public fun onSuccess(permit: Permit) {
        guarded<Unit> {
            if (permit.generation == generation) {
                succeeded()
            }
        }
    }

    /** Reports that the call admitted with [permit] failed in a way that counts against the provider's health. */
    public fun onFailure(permit: Permit) {
        guarded<Unit> {
            if (permit.generation == generation) {
                failed()
            }
        }
    }

    private fun succeeded() {
        when (current) {
            CircuitState.CLOSED -> record(failure = false)
            CircuitState.HALF_OPEN -> {
                trialSuccesses++
                if (trialSuccesses >= config.halfOpenTrialCalls) {
                    moveTo(CircuitState.CLOSED)
                }
            }
            CircuitState.OPEN -> Unit
        }
    }

    private fun failed() {
        when (current) {
            CircuitState.CLOSED -> {
                record(failure = true)
                if (recorded >= config.minimumCalls && failureRate() >= config.failureRateThreshold) {
                    moveTo(CircuitState.OPEN)
                }
            }
            CircuitState.HALF_OPEN -> moveTo(CircuitState.OPEN)
            CircuitState.OPEN -> Unit
        }
    }

    private fun <T> guarded(action: () -> T): T {
        val (result, published) = synchronized(lock) {
            val value = action()
            val transitions = pending.toList()
            pending.clear()
            value to transitions
        }
        published.forEach(onTransition)
        return result
    }

    private fun advance() {
        if (current == CircuitState.OPEN && !clock.instant().isBefore(openedAt.plus(config.openDuration))) {
            moveTo(CircuitState.HALF_OPEN)
        }
    }

    private fun failureRate(): Double = failures.toDouble() / recorded

    private fun record(failure: Boolean) {
        if (recorded == window.size) {
            // The window is full: the oldest outcome, about to be overwritten, drops out of the count.
            if (window[next]) {
                failures--
            }
        } else {
            recorded++
        }
        window[next] = failure
        if (failure) {
            failures++
        }
        next = (next + 1) % window.size
    }

    private fun moveTo(target: CircuitState) {
        val now = clock.instant()
        pending += CircuitTransition(providerId, current, target, now)
        current = target
        generation++
        when (target) {
            CircuitState.OPEN -> openedAt = now
            CircuitState.HALF_OPEN -> {
                trialPermitsLeft = config.halfOpenTrialCalls
                trialSuccesses = 0
            }
            CircuitState.CLOSED -> {
                window.fill(false)
                recorded = 0
                next = 0
                failures = 0
            }
        }
    }
}
