package io.github.sidchi.tax.resilience

import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A clock that only moves when a test moves it. Safe to advance from a provider running on another thread. */
class MutableClock(start: Instant = Instant.parse("2026-01-15T10:00:00Z")) : Clock() {
    private val now = AtomicReference(start)

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now.get()

    fun advance(duration: Duration) {
        now.updateAndGet { it.plus(duration) }
    }
}

/** A sleeper that does not sleep: it records each backoff and moves [clock] forward by it. */
class RecordingSleeper(private val clock: MutableClock) : Sleeper {
    val sleeps: MutableList<Duration> = CopyOnWriteArrayList()

    override fun sleep(duration: Duration) {
        sleeps += duration
        clock.advance(duration)
    }
}

/**
 * A provider that plays back a script, one step per call, and fails the test on an unscripted call. Answers are
 * calculated by the sample rule table, so they are real, internally consistent quotes.
 */
class ScriptedProvider(override val id: ProviderId = REMOTE) : TaxProvider {
    private val script = ConcurrentLinkedQueue<(TaxRequest) -> TaxQuote>()
    private val callCount = AtomicInteger()

    val calls: Int get() = callCount.get()

    fun then(step: (TaxRequest) -> TaxQuote): ScriptedProvider = apply { script.add(step) }

    fun thenAnswer(times: Int = 1): ScriptedProvider = apply { repeat(times) { then { rules.quote(it) } } }

    fun thenFail(times: Int = 1, failure: () -> Throwable = { unavailable() }): ScriptedProvider =
        apply { repeat(times) { then { throw failure() } } }

    fun unavailable(reason: String = "HTTP 503"): TaxProviderException.Unavailable =
        TaxProviderException.Unavailable(id, reason)

    override fun quote(request: TaxRequest): TaxQuote {
        callCount.incrementAndGet()
        val step = checkNotNull(script.poll()) { "Unexpected call #$calls to $id" }
        return step(request)
    }

    companion object {
        val REMOTE = ProviderId("remote")
        val rules = RuleTableProvider(SampleRuleTable.TABLE)
    }
}
