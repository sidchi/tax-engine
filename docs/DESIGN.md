# Design notes: tax trade-offs

The README says *what* tax-engine does. This document is about *why*, for the four decisions where reasonable
engineers disagree: rounding, provider fallback, refund recalculation and nexus. Each section states the decision,
what it costs, and what I would change at larger scale. All rates in this repo are synthetic samples; the
reasoning is the point, not the numbers.

Contents: [Rounding](#rounding) · [Provider fallback](#provider-fallback) ·
[Refund recalculation](#refund-recalculation) ·
[Nexus](#nexus-deciding-where-the-seller-collects) · [Smaller decisions](#smaller-decisions) ·
[Questions a reviewer might ask](#questions-a-reviewer-might-ask)

## Rounding

**Decision.** Money is exact `BigDecimal` and never rounds implicitly. There is exactly one place cents are decided,
`QuoteCalculator`, and the policy is part of the request: *per line* or *per invoice*, with an explicit
`RoundingMode`. Providers contribute rates, not cents.

**Why.** Rounding is a jurisdictional rule, not a numeric detail, and the two common policies disagree. Three
0.99 USD lines at 7.25% owe 0.21 rounded per line (3 × 0.07) but 0.22 rounded per invoice (0.2153 on the 2.97
subtotal → 0.22). One cent per invoice is nothing; across a million invoices it is a reconciliation break with an auditor.
If each provider adapter rounded on its own, switching providers would silently change what customers pay.

**How it works, and the cost of it.**

- *Per invoice* rounds each jurisdiction-and-rate total once, then allocates the rounded tax back to lines by
  largest remainder, so lines still add up to the summary. The cost is that a line's tax depends on the other lines;
  adding an item can move a cent on an old one. That is inherent in the policy, and the API reports it by line so a
  client can show it.
- *Tax-inclusive* pricing extracts tax from a gross price (`amount × rate / (1 + combined rate)`) and subtracts the
  rounded tax from the line to get the net. The price the customer sees never moves, and only the split between net
  and tax depends on the rounding mode. 9.99 EUR at 20% is 1.67 tax under `HALF_UP` and 1.66 under `HALF_EVEN`.
- Stacked levies **add**; there is no tax-on-tax. Some real jurisdictions compound. The cost of ignoring that is a
  wrong answer there, so a provider that needs it must model it explicitly (see "what I'd change").
- Rounding happens at currency precision, taken from ISO 4217 (JPY 0, USD 2, KWD 3), never a hard-coded 2.

**Provider totals are a cross-check, not a source of truth.** The Vertex-style adapter takes the provider's
per-jurisdiction rates, recomputes with the shared calculator, and rejects the response if the provider's own line
totals differ by more than one minor unit per jurisdiction. That catches "its reported rates aren't what it charged"
without letting the provider's rounding leak in. The exception is *distribute tax*: there the caller already charged
a total, so the provider's split is used as-is but must add to the charged tax exactly.

**What I'd change at scale.** Model compounding and per-jurisdiction rounding rules as data on the jurisdiction
(not request-level policy), because in practice the *jurisdiction* dictates the method, not the merchant. The current
request-level policy is the right shape for a single-merchant engine and the wrong one for a multi-tenant filer.

## Provider fallback

**Decision.** When the provider is unavailable, the engine may answer with an **estimate**, but only an estimate it
can defend, and it must say so: `estimated = true`, stored on the transaction, inherited by its refunds, and queued
for reconciliation. Otherwise it fails the request with a retryable 503.

**Why not just fail?** A tax provider is on the checkout path. If every provider incident is a checkout outage,
the merchant is coupled to their provider's availability for revenue. **Why not always estimate?** Because
under-collected tax is the merchant's liability and over-collected tax is the customer's money. A wrong guess is a
compliance problem, so the failure mode that looks friendlier is not obviously the right one.

**The line the engine draws.**

| Condition | Result |
|-----------|--------|
| Provider answers | Normal quote |
| Provider unavailable, *every* line has a snapshot ≤ `max-age` old, from the **same tax-point month** | Estimate from cached levies, `estimated = true`, enqueue for re-quote |
| Anything missing (new address, new product, stale or cross-month snapshot) | Rethrow the original failure: 503 + `Retry-After` |
| Provider returns garbage (`InvalidResponse`) | Not retried; counts against the breaker; surfaces as 502 until the breaker opens and the fallback takes over |

The *same month* rule exists because rates change at month and quarter boundaries; a snapshot from the 30th says
little about the 2nd. The cache is keyed by city as well as ZIP because local rates follow city limits that ZIP
codes straddle. It leaves out street lines, which rarely change the rate, so personal data stays out of the cache.
Free (zero-amount) lines and estimated quotes are never learned from: a trial line can't teach "exempt", and
estimates can't feed on each other.

**Resilience decisions that are easy to get wrong.**

- *Retries have a time budget, not only an attempt count.* A retry starts only if backoff plus a full timeout still
  fits in `max-elapsed`. With a 2 s timeout, there is no time for another attempt, so the customer isn't made to wait
  6 s for a result the fallback could give now.
- *Bad data and downtime are the same to the breaker, different to the retrier.* Retrying a provider that returns
  nonsense is pointless; leaving it half-open forever is dangerous. So `InvalidResponse` is not retried but does trip
  the breaker, and an open breaker becomes `Unavailable`, which is what the fallback acts on.
- *Breaker permits carry a generation.* A slow call that began before the circuit opened can't close it again when
  it finally returns.
- *Reconciliation re-quotes through the resilient provider, never the fallback*, otherwise an estimate could
  "confirm" itself.
- *Reconciliation reports; it never adjusts.* `Confirmed`, `Drifted` (with the signed difference), `Deferred` and
  `Abandoned` are facts. Absorbing the difference or charging the customer is a business decision, and the engine has
  no business making it silently.

**Why no resilience library?** The policies are small, and each one is tested against a fake clock, which is far
easier when the clock is a constructor argument rather than a framework's internal. The trade-off is owning the
code. For a team that already runs Resilience4j, adopting it behind the same `TaxProvider` decorator seam would be a
reasonable swap; the seam is why that's cheap.

**What I'd change at scale.**

- The reconcile queue is in memory and bounded. A restart can drop a *task*, but never the *fact* that tax was
  estimated, which is in the database, so a sweep can rebuild the queue. A durable queue (an outbox table) is the
  next step once estimated volume matters.
- A second provider as an alternate route would beat cached estimates as the first fallback. The SPI makes that a
  router decorator; I didn't build it because a second *real* provider is exactly what the repo can't have.

## Refund recalculation

**Decision.** A refund is computed from the **committed** quote, pro rata, per jurisdiction. It never re-asks the
provider and never uses today's rates.

**Why.** The tax to credit is the tax that was charged and reported. Recalculating at current rates would credit a
different amount than the customer paid whenever a rate changed between sale and refund, and the credit would no
longer reverse the filed amount. Using the stored levies also means a refund works when the provider is down.

**The rounding trap.** Rounding each refund on its own strands or invents cents. A 0.10 tax refunded in thirds credits
0.03 three times and leaves a cent. The engine instead tracks cumulative credit per line and jurisdiction:

```
credited so far after this refund = round(charged tax × refunded so far / line amount)
this refund credits               = that − credited before
```

Error can't accumulate, credits never exceed what was charged, and the refund that empties a line credits exactly
the remainder. A property test splits refunds randomly under four rounding modes and both pricing modes and checks
the totals tie out.

**Amounts are in the line's own terms:** pre-tax for US sales tax, tax-inclusive for EU VAT, because that's what the
customer was charged and what a support agent can say out loud ("refund 40.00 of the 100.00 seat").

**Voiding vs refunding.** Void means the sale never happened (failed payment, abandoned checkout) and nothing is
reported. Once any credit has been issued, the transaction can no longer be voided; the rest must be refunded.
That keeps the reported history honest: a credit can't be un-issued by pretending the sale didn't exist.

**Concurrency.** Racing refunds are serialized with an optimistic-lock `version`; the loser reloads and re-applies to
the fresh state, so two refunds can't both spend the same quarter of a line. The provider is called outside any
database transaction so a slow provider never holds a row lock. A test races eight refunds for four available
quarters.

**Subscriptions follow the same rule.** A mid-cycle upgrade *credits* the unused days of the old items from their
committed transactions' own levies, and *charges* the new items at the rates for the change date. So a customer who
moved out of a city before upgrading still gets the city tax back that they paid, while the new charge owes state
tax only. Credits reverse; charges calculate.

**Cost.** The engine can't reflect a retroactive rate correction by a provider ("the rate was wrong all along").
That is a different workflow, a correction with its own document, and it is deliberately not a side effect of a
refund.

## Nexus: deciding where the seller collects

**Nexus** is the question *before* rates: does the seller have an obligation to collect tax in this jurisdiction at
all (registration, physical presence, or exceeding an economic threshold such as a sales amount or transaction
count)? Rates answer "how much if so".

**Decision.** `tax-core` models it as a pure policy that sits *around* a provider rather than inside one:

```kotlin
interface NexusPolicy {
    fun decide(jurisdiction: Jurisdiction, on: LocalDate): NexusDecision   // REGISTERED, THRESHOLD_EXCEEDED,
}                                                                          // NOT_REGISTERED, BELOW_THRESHOLD
```

- `RegistrationTable` answers "registered on this date?" with the same half-open `[from, until)` convention as
  `DatedRate`, so a replaced registration has no gap or overlap, and overlapping rows are rejected at load time.
- `EconomicThreshold` is a sales amount, a transaction count or both, tested against the trailing twelve months in a
  `SalesActivityLedger`. Whether the figure must be *met* or *exceeded* varies by jurisdiction, so it is data
  (`inclusive`), defaulting to the cautious reading.
- `RegistrationNexusPolicy` composes them: a registration wins, otherwise a threshold is consulted, otherwise the
  answer is `NOT_REGISTERED`. The reason travels with the decision, so "why wasn't I charged tax in X?" has the same
  explainability as "why 8.875%?".
- `NexusAwareTaxProvider` decorates any `TaxProvider`. It asks the delegate what would be owed, asks the policy which
  levies to keep, and **recalculates** from the remaining rates with `QuoteCalculator`. It does not subtract amounts
  from the delegate's quote, because that is wrong in two cases: under tax-inclusive pricing the customer's price is
  fixed, so removing a levy changes how much of that price is tax (a 100.00 gross price at 6.5% alone owes 6.10, but
  the state's share of the original 10.1% split was 5.90); and under per-invoice rounding the allocation of cents
  depends on which levies remain. When nothing is dropped, the delegate's quote is returned untouched.

**Why a decorator, not a feature of each provider.** A remote provider usually applies the merchant's registrations on
its side, but not every provider does and the rule-table provider cannot. Keeping nexus outside means the same
answer, and the same explanation, whichever provider quoted, including the cached-rate fallback.

**Trade-offs.**

- *Statefulness.* Threshold tracking makes the tax on this sale depend on *prior* sales. The ledger is therefore
  idempotent by key: replaying an entry is a no-op and reusing a key with different content is an error, so retries
  and redeliveries cannot push a seller over a line. Concurrent redelivery is covered by a test.
- *Refunds.* A refund reduces sales but not the transaction count (entry `transactions = 0`), the conservative
  reading; jurisdictions differ and a per-jurisdiction rule would be a small extension of `SalesEntry`.
- *Fails toward "not collected".* An unknown jurisdiction is `NOT_REGISTERED`. That is the opposite bias to the
  provider SPI, which fails closed, and it is deliberate: the policy is the seller's explicit statement of where they
  collect, and a missing row is something to find in a table, not to guess. The cost is that a registration missing
  from the table silently undercharges, which is why every dropped levy is reported in `NexusQuote.notCollected` for
  logging and audit.
- *No grace period.* Real jurisdictions give time to register after crossing a threshold. Here, crossing creates the
  obligation from the next sale; model the grace period by data (a registration with a future start), not code.
- *Marketplace facilitators*, where the platform collects instead of the seller, are another axis and are not modeled.

**Not yet done.** `tax-service` does not apply the policy: wiring (configuration, a ledger fed from committed
transactions, the explanation in API responses, audit events for threshold crossings) is roadmap item 13.

### In the service

- **Where a sale went is stored, not derived.** A below-threshold sale has no levy left on its quote, so the ledger
  cannot be rebuilt from quotes. Each transaction keeps the destination country and region (no street) and the
  decisions made at quote time, which also makes a replayed quote explain itself identically.
- **Fed inside the commit.** Ledger rows are written in the same database transaction as the commit, void or refund,
  like the audit log: no outbox, no lag, no drift. The cost is that the ledger must live in the same database.
- **Crossings need serialization.** Two concurrent commits can each read a total below the line under READ COMMITTED
  and both miss the crossing. A per-jurisdiction advisory lock, taken only where a threshold exists, serializes
  them. A very busy jurisdiction would contend on it; the next step would be a running counter row, or asynchronous
  evaluation from an outbox.
- **Outside the fallback.** The nexus filter wraps the cached-rate fallback, so the cache holds everything the
  provider levies and reconciliation of estimates compares like with like.

**Known limits.** Sales in a currency other than the threshold's count as transactions but add no amount. Daily
provider reconciliation will report a mismatch if a remote provider books tax that nexus removed here, so keep the
provider's registrations in step. An address correction or mid-cycle change counts its new charge as a transaction.
Transactions stored before this feature have no destination and do not count.

## Smaller decisions

| Decision | Reason | Cost |
|----------|--------|------|
| Money as decimal **strings** in the API, bounded notation only | No client parses money into a float; `1e999999999` can't be used to exhaust memory | Clients must send strings |
| Idempotency by key **plus** request fingerprint (SHA-256 of a canonical form) | Same key + same request replays; same key + different request is a 422 instead of a silent wrong answer; `19.9` and `19.90` match | Fingerprint covers the street but the street is never stored |
| Documents append-only **by database trigger** | Charged tax is a record; a correction is a new document, enforced where a buggy code path can't bypass it | A table owner can still disable triggers, hence the audit chain |
| Hash-chained audit events | Triggers stop mistakes, not someone with owner rights; the chain makes mid-log edits detectable and `verify` names the first bad event | A truncated *tail* needs the head hash stored somewhere the DB owner can't write (not built) |
| Audit events derived from the state transition, written in the same DB transaction | A writer can't forget to log; a rolled-back change leaves no event; replays log nothing | Audit is coupled to the repository's transaction |
| Reconciliation compares **net tax per transaction**, not event streams | Robust to a provider recording a refund as a credit document or an amended original | Loads whole transactions per day; at volume, aggregate in SQL and load only mismatches |
| Tolerance defaults to **zero** | A one-cent drift usually means two rounding policies disagree: a bug to find, not noise to hide | More alerts at the start |
| Estimated flag stored on the transaction, not only in the queue | The queue may lose tasks; the fact of estimation must not be lost | One more column |
| No auth in the API | Meant to run behind a gateway or mesh that owns caller identity | Not safe to expose directly |

## Questions a reviewer might ask

**Why is the tax calculation not in the provider?** So that moving providers (or falling back to cached rates)
cannot change a customer's price. The provider is the source of *rates and rules*; the engine owns the *money*.

**What stops a retried commit from double-reporting?** Commit is a no-op on a committed transaction, quote and
refund are protected by idempotency keys plus a fingerprint, and writers are serialized by optimistic locking.

**What happens if the process dies halfway through a subscription upgrade?** The change commit is a resumable saga:
claim (`QUOTED → APPLYING`), commit the new charge, issue each credit under one refund key per change, mark the
replaced charges. Every step is idempotent, so calling commit again finishes it.

**What would you build next?** A durable reconcile queue (outbox), jurisdiction-level rounding and compounding
rules, wiring the nexus policy into the service, and authenticated
per-merchant tenancy, in about that order.
