# tax-engine

[![CI](https://github.com/sidchi/tax-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/sidchi/tax-engine/actions/workflows/ci.yml)

A sales tax and VAT service for subscription commerce, written in Kotlin on Spring Boot 3. It calculates tax through
pluggable providers, manages the **quote → commit → void/refund** lifecycle, and stays correct when a provider is slow
or down.

> **Sample data only.** Provider integrations run against local stubs built from public documentation concepts.
> Every rate, address and jurisdiction in this repo is a synthetic or clearly labeled sample, not authoritative tax
> data, and there are no real provider credentials anywhere.

> **Status:** domain model, quote math, the provider SPI and an in-house rule-table provider in `tax-core`, a
> Vertex-style adapter tested against a WireMock stub, the quote → commit → void/refund lifecycle persisted in
> PostgreSQL, resilience around providers (timeouts, retries, circuit breakers, a flagged cached-rate fallback with
> reconciliation), subscription tax (renewals, proration and credits, address changes, trial conversion), an audit
> log with daily reconciliation against the provider's records, and a REST API with OpenAPI docs, Prometheus metrics, a
> Docker Compose stack and a k6 load test. Architecture diagrams and design notes are in [`docs/`](docs). See
> [ROADMAP.md](ROADMAP.md) and the [CHANGELOG](CHANGELOG.md).

## The problem

Charging tax on a one-off order is a lookup. Charging it on subscriptions, at scale, is a distributed-systems
problem wearing an accounting hat:

- **Tax is a two-phase transaction.** A checkout gets a *quote*; only a paid invoice gets *committed* to the
  provider, which is what ends up on the filed return. Failed payments must not leave committed tax behind, and a
  refund must reverse exactly what was committed — no more, no less.
- **Providers are remote, slow and occasionally down.** A renewal run can't stall because the tax API has a bad
  minute, yet guessing tax wrong is a compliance problem. The engine needs timeouts, a circuit breaker per provider
  and a clearly flagged *estimated* fallback that is reconciled later.
- **Rounding is policy, not an afterthought.** Per-line vs. per-invoice rounding, tax-inclusive (EU VAT) vs.
  tax-exclusive (US sales tax) pricing, and multi-jurisdiction stacking (state + county + city + district) each
  change the cents a customer pays.
- **Subscriptions keep changing underneath the tax.** Mid-cycle upgrades prorate, address changes move the
  customer into a new jurisdiction, trials convert to paid, and partial refunds need recalculation against the
  original rates, not today's.
- **Every number must be explainable later.** Auditors and support ask "why did this customer pay 8.875%?" months
  after the fact, so every quote, commit and void is recorded immutably and reconciled against the provider.

## Architecture

The sketch below is the short version. [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) has rendered component,
lifecycle and outage-sequence diagrams, and [`docs/DESIGN.md`](docs/DESIGN.md) explains the trade-offs (rounding,
provider fallback, refund recalculation, nexus).

```
            checkout / renewal / refund (billing system)
                              │  REST
                              ▼
   ┌──────────────────────────────────────────────────────────────────┐
   │ tax-service  (Spring Boot)                                       │
   │                                                                  │
   │  TaxController ──► TransactionService                            │
   │                    quote → commit → void / refund                │
   │                    idempotency keys, state machine               │
   │                         │                 │                      │
   │                         ▼                 ▼                      │
   │                  ProviderRouter       AuditLog ──► reconcile job │
   │    timeout · retry · breaker per provider                        │
   │                 │                     │                          │
   │                 ▼                     ▼                          │
   │        cached-rate fallback     Postgres (Flyway)                │
   │        ("estimated" + reconcile-later queue)                     │
   └───────────┬───────────────────────────┬──────────────────────────┘
               ▼                           ▼
     ┌──────────────────┐        ┌──────────────────────┐
     │ RuleTableProvider│        │ Vertex-style adapter │ ──► WireMock stub
     │ (sample rates)   │        │ (public concepts)    │
     └──────────────────┘        └──────────────────────┘
       both implement the TaxProvider SPI in tax-core (no Spring)
```

## Walkthrough

A five-minute tour of a checkout, with the sample rule table. It needs only Docker for the database:

```bash
./gradlew :tax-service:bootTestRun     # service on :8080 with a throwaway PostgreSQL container
```

(`docker compose up --build` instead runs the same API against the WireMock "provider"; its stub answers one fixed
quote, so the numbers below won't match.) Everything is **sample data**: a WA address in the invented `980xx` city,
at rounded, illustrative rates.

**1. Quote.** 100.00 of SaaS to a Washington address on 15 January 2026. The sample table stacks a 6.5% state levy and
a 3.6% city levy:

```bash
curl -s localhost:8080/v1/transactions \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' -d '{
    "currency": "USD", "transactionDate": "2026-01-15",
    "lines": [{"id": "seat", "taxCode": "SAAS", "unitPrice": "100.00"}],
    "shipTo": {"line1": "100 Sample Street", "city": "Sampleville",
               "region": "WA", "postalCode": "98000", "country": "US"}
  }'
```

The response is `201` with `status: QUOTED`, `subtotal: "100.00"`, `totalTax: "10.10"` (6.50 state + 3.60 city) and
`grandTotal: "110.10"`. Send the same request with the same key and you get the same transaction back; the same key
with a different body is a `422 idempotency-key-reused`. Change `transactionDate` to `2026-04-15` and the city rate
becomes 3.7%, so the tax is 10.20: rates are dated, not "current".

**2. Commit** once the payment succeeds. This makes exactly the quoted tax final; it never re-quotes:

```bash
curl -s -X POST localhost:8080/v1/transactions/$ID/commit        # safe to retry
```

**3. Partial refund.** Credit 40.00 of the line, in the terms it was priced in. The tax credited is the committed
tax pro rata, not today's rates: 4.04 (2.60 state + 1.44 city).

```bash
curl -s localhost:8080/v1/transactions/$ID/refunds \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1-refund-1' \
  -d '{"currency": "USD", "lines": [{"lineId": "seat", "amount": "40.00"}]}'
```

The status is now `PARTIALLY_REFUNDED` and `netTax` is `6.06`. A refund has its own key because two refunds of the
same amount can both be real.

**4. What you can't do.** `POST .../void` now returns `409 illegal-transition`: once a credit exists, the rest has
to be refunded, not erased. Refunding `{"full": true}` credits the remaining 6.06 and ends in `REFUNDED`.

**5. Tax-inclusive pricing.** For EU VAT, prices already include tax. Send `"pricingMode": "TAX_INCLUSIVE"`,
`"currency": "EUR"`, a 119.00 `SAAS` line and a German `shipTo` (`"country": "DE"`; outside the US, region and postal
code are optional). The 19% sample rate gives `totalTax: "19.00"` on a `grandTotal` of `"119.00"`: the customer's price
doesn't move, only its split between net and tax.

**6. Look at the plumbing.** `GET /swagger-ui.html` for the API, `GET /actuator/prometheus` for the metrics (provider
latency, circuit state, estimated quotes waiting), and the [design notes](docs/DESIGN.md) for what happens when the
provider is down.

## Domain model

Everything lives in `tax-core` (`io.github.sidchi.tax.domain` and `.calculation`), in plain Kotlin.

| Type | Role |
|------|------|
| `Money` | `BigDecimal` + ISO 4217 currency. Arithmetic is exact and never rounds; the only way to currency precision is `rounded(mode)`. Equality is numeric (`1.0 == 1.00`), mixing currencies throws. |
| `TaxRate` | Exact, normalized fraction (`7.25%` = `0.0725`), 0–100%. Zero is a valid, *zero-rated* rate. |
| `TaxableLine` | Line id, `ProductTaxCode`, unit price, (possibly fractional) quantity and discounts. Fixed and percentage discounts are both taken from the gross amount, so their order never matters. |
| `Address`, `Jurisdiction` | Ship-to/bill-to addresses (US addresses must carry state and ZIP) and taxing authorities at country, state, county, city or district level. |
| `TaxRequest` | Lines + addresses + `PricingMode` (tax-exclusive or tax-inclusive) + `RoundingPolicy` (per line or per invoice, with an explicit `RoundingMode`). Ship-to sources tax; bill-to is the fallback for digital sales. |
| `TaxQuote` | Per-line tax with per-jurisdiction detail, plus a summary by jurisdiction **and rate** (so standard and reduced VAT are reported separately). Line tax always adds up to the summary. |
| `QuoteCalculator` | The money math every provider shares. Providers decide *which* rates apply; this decides the cents. |

How a quote is calculated:

1. **Line amount** = unit price × quantity − discounts, rounded to the currency's minor unit (2 for USD, 0 for JPY,
   3 for KWD). That is the price on the invoice line.
2. **Exact tax** per line and jurisdiction: `amount × rate` (tax-exclusive) or
   `amount × rate / (1 + combined rate)` (tax-inclusive). Stacked rates add up; no tax-on-tax.
3. **Rounding.** *Per line*: every line/jurisdiction amount is rounded. *Per invoice*: each jurisdiction-and-rate
   total is rounded once, then allocated back to lines by largest remainder so lines still reconcile. Three
   0.99 USD lines at 7.25% owe 0.21 per line but 0.22 per invoice; the tests pin both.
4. **Net of tax.** Tax-exclusive: the line amount. Tax-inclusive: the line amount minus its rounded tax, so the
   customer-facing price never moves (9.99 EUR at 20% is 1.67 tax with `HALF_UP` and 1.66 with `HALF_EVEN`, and
   9.99 either way).

A provider must return a rate list for *every* line (empty means exempt); a missing line is an error rather than
a silent zero, because an undercharge is the expensive failure in tax.

## Providers

Providers implement the `TaxProvider` SPI (`io.github.sidchi.tax.provider`): given a `TaxRequest`, return a
`TaxQuote`, or throw a sealed `TaxProviderException`. A provider decides *which* rates apply and delegates the cents
to `QuoteCalculator`, so rounding is identical whichever provider answered. Providers fail closed: an address they
cannot source, or a rate missing for the transaction date, is an exception, never a zero-tax quote.

**`RuleTableProvider`** (`.provider.ruletable`) is the in-house, in-process provider. A `RuleTable` holds one
`JurisdictionRule` per jurisdiction:

| Piece | Role |
|-------|------|
| `AddressMatcher` | Country, optional region, optional postal-code prefixes. Local levies stack on top of state ones. |
| `DatedRate` | Standard rate over a half-open date range `[from, until)`, so a rate change has no gap and no overlap; overlaps are rejected when the table is built. |
| `Taxability` | Per product tax code: `Standard`, `Reduced(rate)`, `ZeroRated` or `Exempt`. Codes are matched hierarchically on `.`, so `DIGITAL.EBOOK.AUDIO` inherits `DIGITAL.EBOOK`'s rule. |

Zero-rated and exempt both charge nothing but are reported differently: a zero-rated line shows up as a 0% levy
(it goes on the VAT return), an exempt line has no levy at all. A jurisdiction that taxes nothing, like a state
with no sales tax, is a rule that exempts everything, so "no tax here" is always stated in the table.

`SampleRuleTable` is a **sample** table (rounded, illustrative rates and invented local jurisdictions; not tax
advice) covering a WA state + city levy with a rate change, CA with SaaS exempt, OR with no sales tax, and DE/FR/IE
VAT with reduced, zero-rated and exempt products.

### Vertex-style adapter

**`VertexTaxProvider`** (module `tax-provider-vertex`) talks to a REST API shaped like the public Vertex O Series v2
documentation: an OAuth 2.0 client-credentials token, then one `supplies` endpoint whose `saleMessageType` selects
the operation. It is verified against a WireMock stub with synthetic fixtures; it has never seen a real provider,
real credentials or proprietary material.

| Call | Sale message type | Effect |
|------|-------------------|--------|
| `quote(request)` (the SPI) | `QUOTATION` | Calculate only; the provider records nothing. |
| `invoice(request, documentNumber)` | `INVOICE` | Calculate and record in the provider's tax journal (what gets filed). |
| `distributeTax(request, documentNumber, chargedTax)` | `DISTRIBUTE_TAX` | The caller already charged tax per line; the provider splits it across jurisdictions and records it. |

Design choices worth knowing:

- **Rates from the provider, cents from the engine.** For quotes and invoices the provider's per-jurisdiction rates
  go through `QuoteCalculator`, so rounding is identical to every other provider. The provider's own line totals
  are then cross-checked; a gap of more than one minor unit per jurisdiction means its reported rates are not what
  it charged, and the response is rejected. Distribute-tax is the exception: the total is fixed by the caller, so the
  provider's split is used as-is but must add up to the charged tax exactly, in whole cents.
- **Fail closed, classified.** Every failure is a `TaxProviderException`: `Unavailable` (timeout, connection
  failure, 401/403 after one token refresh, 408, 429, 5xx), `Rejected` (other 4xx, or a product code with no mapped
  provider class) or `InvalidResponse` (unparseable body, a missing or duplicated line, an unknown tax result, a rate
  outside 0–100%). Nothing is defaulted to zero tax.
- **Product codes are mapped, never passed through.** `ProductClassMapping` maps the engine's codes to provider
  classes hierarchically (`DIGITAL.EBOOK` falls back to `DIGITAL`); an unmapped code is rejected, because a provider
  that doesn't know a class usually taxes it as general goods.
- **Privacy in errors.** Messages carry status codes and the provider's machine-readable error codes, never its
  free-text details (which echo the customer's street address) and never the client secret.
- **No retries beyond a token refresh.** Backoff, retry budgets and circuit breaking are per-provider policy for the
  resilience layer (roadmap item 6), not something each adapter should reinvent.

Credentials come from `ClientCredentials.fromEnvironment()` (`VERTEX_CLIENT_ID`, `VERTEX_CLIENT_SECRET`); endpoint
paths, timeouts and the token refresh margin are in `VertexConfig`. The request and response bodies the tests pin
live in [`tax-provider-vertex/src/test/resources/vertex`](tax-provider-vertex/src/test/resources/vertex).

### Golden-file tests

The tricky cases (stacked levies, a rate change, exemptions, zero-rated and reduced VAT, tax-inclusive extraction,
per-line vs. per-invoice rounding) are pinned as golden files in
[`tax-core/src/test/resources/golden/rule-table`](tax-core/src/test/resources/golden/rule-table), each a readable
receipt of one quote. To regenerate them after an intended change:

```bash
./gradlew :tax-core:test -PupdateGolden   # rewrite golden files from current output
git diff tax-core/src/test/resources/golden  # review: a changed golden file is a changed tax result
```

## Transaction lifecycle

A `TaxTransaction` (`tax-core`, `io.github.sidchi.tax.lifecycle`) carries one calculation from quote to its end. It
is an immutable aggregate; `TransactionService` in `tax-service` loads it, applies an operation and saves it.

```
           commit                 refund (part)            refund (rest)
  QUOTED ─────────► COMMITTED ─────────────► PARTIALLY_REFUNDED ─────────► REFUNDED
    │                   │  └───────────────── refund (all) ───────────────────▲
    │ void              │ void
    ▼                   ▼
  VOIDED ◄──────────────┘
```

| Operation | What it does | Safe to retry because |
|-----------|--------------|-----------------------|
| `quote(key, request)` | Asks the provider, stores the quote as document 0. | Idempotency key + request fingerprint: same key and request returns the stored transaction; same key, different request is an `IdempotencyConflict`. |
| `commit(id)` | Makes exactly the quoted tax final. Never re-quotes: the customer pays what they were shown. | Committing a committed transaction is a no-op. |
| `void(id)` | The sale never happened (abandoned checkout, failed payment). Nothing is reported. | Voiding a voided transaction is a no-op. |
| `refund(id, key, request)` | Credits tax back for whole lines, part of a line, or everything left, as a new document. | Its own idempotency key, because two refunds of 10.00 can both be real. |

Design choices worth knowing:

- **Refunds recalculate from the committed quote, not from today's rates.** A refund amount is in the terms the
  line was priced in (pre-tax for US sales tax, tax-inclusive for EU VAT), and its tax is the committed line tax
  pro rata, per jurisdiction.
- **Cumulative rounding.** After each refund, the total credited on a line in a jurisdiction is
  `round(charged tax × refunded so far / line amount)`, and the refund credits the difference. Rounding error can't
  accumulate, credits never exceed what was charged, and the refund that empties a line credits exactly the
  remainder. Rounding each refund on its own would credit 0.03 three times for a 0.10 tax refunded in thirds and
  strand a cent; a property test checks random splits under four rounding modes and both pricing modes.
- **A void is not a refund.** Once a credit has been issued (and possibly reported), the transaction can no longer be
  voided; the rest has to be refunded.
- **The provider is called outside any database transaction**, so a slow provider never holds a connection or a row
  lock. Concurrent writers are serialized by optimistic locking (`version` column): the loser reloads and re-applies
  its operation to the fresh state, so racing refunds can't over-credit. A test races eight refunds for four
  available quarters of a line to prove it.
- **Fingerprints, not request bodies.** Idempotency compares a SHA-256 over a canonical form of the request
  (`19.9` and `19.90` are the same price). The street address is part of the digest but never stored.

### Persistence

PostgreSQL, schema managed by Flyway (`tax-service/src/main/resources/db/migration`), accessed with plain SQL
through Spring's `JdbcClient`:

| Table | Holds |
|-------|-------|
| `tax_transaction` | Header: idempotency key (unique), fingerprint, provider, status, currency, pricing and rounding policy, whether the quote was `estimated`, tax point date, optimistic-lock `version`. |
| `tax_document` | Document 0 is the quote; 1..n are refund credits with their own idempotency key and fingerprint. |
| `tax_document_line`, `tax_document_levy` | Per-line taxable amounts and per-line, per-jurisdiction rate and tax, normalized so filing and reconciliation can sum by jurisdiction in SQL. |

Documents are **append-only**, enforced by database triggers, not just by convention: charged tax is a record, so
changing it means issuing a new document. Amounts are unconstrained `NUMERIC`, so each currency keeps its exact
minor-unit scale. Tests run against a real PostgreSQL 16 in Docker via Testcontainers.

## Resilience

A tax provider sits on the checkout path, so its outages become checkout outages unless the engine absorbs them.
Everything here lives in `tax-core` (`io.github.sidchi.tax.resilience`) as plain decorators of the `TaxProvider`
SPI, with no resilience library: the policies are small, and every one of them is tested against a fake clock.

```
TransactionService
  └─ CachedRateFallbackProvider   provider unavailable → estimate from cached rates, flag it, queue it
       └─ ResilientTaxProvider    per-attempt timeout · retries with full-jitter backoff · circuit breaker
            └─ upstream provider  rule table, Vertex adapter, …
Reconciler (scheduled) ──re-quotes queued estimates through ResilientTaxProvider, never through the fallback
```

**What counts as a failure.** The classification drives both retrying and the breaker:

| Failure | Retried | Counts against the breaker |
|---------|---------|----------------------------|
| `Unavailable` (connection, 5xx, throttling, our own timeout) | yes | yes |
| `InvalidResponse` (the answer doesn't add up) | no | yes |
| `Rejected`, `UnsupportedAddress`, `RateNotAvailable` | no | no: the provider answered |

A provider that keeps returning garbage trips the breaker exactly like one that is down, and an open breaker turns
into `Unavailable`, which is what the fallback acts on. So "bad data" fails loudly at first and degrades to estimates
only once it is clearly systemic.

**Retries have a time budget**, not just an attempt count: a retry is only started if it could finish (backoff plus a
full timeout) within `max-elapsed`. After a 2-second timeout there is no time for another, so the request goes
straight to the fallback instead of making the customer wait 6 seconds.

**The circuit breaker** is count-based over a sliding window, with a minimum number of calls before it acts and a
half-open state that needs every trial call to succeed. Permits carry the breaker's generation, so a slow call that
started before the circuit opened can't close it again when it finally returns.

**The fallback fails closed.** It learns the levies (jurisdiction + rate) of every successful answer per address and
product. During an outage it recalculates the request from those levies with the shared `QuoteCalculator` and
returns a quote with `estimated = true`, but only if *every* line has a snapshot that is at most `max-age` old and from
the same tax-point month (rate changes take effect at month or quarter boundaries). Anything else rethrows the
original failure: an estimate built on a guess would be worse than a failed checkout.

- The cache key includes the city, not just the postal code, because local rates follow city limits and ZIP codes
  straddle them. Street lines are left out: they rarely change the rate, and leaving them out keeps personal data out
  of the cache.
- Zero-amount lines and estimated quotes are never learned from, so a free trial line can't teach "exempt" and
  estimates can't feed on each other.
- `estimated` is stored on the transaction (Flyway `V2`) and inherited by refund credits. The reconcile queue is in
  memory and bounded, so a restart or a full queue can drop a *task*, but never the fact that tax was estimated:
  reconciliation and filing can always find those transactions in the database.

**Reconciliation** re-quotes queued estimates through the resilient provider and reports `Confirmed`, `Drifted`
(with the signed difference), `Deferred` (still down; requeued) or `Abandoned` (refused, or out of attempts). It only
reports: whether to absorb or adjust a drift is a business decision, and what a person gets told about it is the
job of the daily reconciliation below.

All settings are under `tax-engine.resilience` in `application.yml`; they bind straight onto the core policy types,
so defaults and validation live in one place.

## Nexus

Before rates there is a question of obligation: must the seller collect in this jurisdiction at all? `tax-core`'s
`nexus` package answers it with a `NexusPolicy` (registrations with effective dates, plus economic thresholds tested
against an idempotent trailing-twelve-month `SalesActivityLedger`) and applies it with `NexusAwareTaxProvider`, a
decorator that works with any provider:

```kotlin
val policy = RegistrationNexusPolicy(
    registrations = RegistrationTable(listOf(Registration(washington, LocalDate.of(2026, 1, 1)))),
    thresholds = mapOf(california to EconomicThreshold(Money.of("100000.00", "USD"), 200)),
    ledger = InMemorySalesActivityLedger(Currency.getInstance("USD")),
)
val provider = NexusAwareTaxProvider(RuleTableProvider(SampleRuleTable.TABLE), policy)

val result = provider.assess(request)   // filtered quote + one reasoned decision per jurisdiction
result.notCollected                      // e.g. NOT_REGISTERED, BELOW_THRESHOLD
```

Dropped levies are removed by recalculating the quote, not by subtracting from it, so tax-inclusive prices and
per-invoice rounding stay correct. The reasoning and trade-offs are in the
[design document](docs/DESIGN.md#nexus-deciding-where-the-seller-collects).

### In the service

Filtering is off by default. Turn it on and describe the seller in configuration (sample figures, not tax advice):

```yaml
tax-engine:
  nexus:
    enabled: true
    currency: USD
    registrations:
      - {country: US, level: STATE, code: US-WA, name: Washington, from: 2026-01-01}
    thresholds:
      - {country: US, level: STATE, code: US-CA, name: California, sales-amount: 100000.00, transactions: 200}
```

- Codes are the ones your provider returns. If a provider uses its own ids, add `region:` to the threshold so sales
  can be matched to it by address. Local levies need their own registration rows.
- Quote responses gain `nexus`: one entry per levied jurisdiction with `collected` and a `reason`.
- Committed sales count gross (exempt lines included) and net of tax; refunds and voids take them back. The ledger is
  kept even while filtering is off, so thresholds have history when you turn it on.
- When a commit takes the seller over a threshold without a registration, the crossing is recorded
  (`GET /v1/nexus/crossings`), logged at WARN and counted in `tax.nexus.threshold.crossings`.

## Subscription tax

The billing system owns subscriptions: plans, prices, periods and addresses. The engine keeps only a **charge
ledger** (which transaction line paid for which item and which days), which is what it needs to change a subscription
correctly later. Rules are pure functions in `tax-core` (`io.github.sidchi.tax.subscription`); `tax-service` persists
the ledger and drives the transaction lifecycle.

| Event | Call | Tax effect |
|-------|------|------------|
| First invoice or renewal | `bill(BillingRequest)` | An ordinary transaction, taxed at the tax point's rates and the current address. Commit or void it as usual. |
| Upgrade, downgrade, add-on, seat change, cancellation | `quote(PlanChange)`, then `commit` or `abandon` | Credits the unused days of the old items from their committed transactions; charges the new items for the rest of the period. |
| Customer moved | none | The next invoice or change carries the new address. Past tax stays where it was charged. |
| Address was wrong when billed | `quote(AddressCorrection)`, then `commit` | Credits the invoice and charges it again at the right address, **as of the original tax point**. |
| Trial converts | `bill` the first paid period | `BillingCycle` re-anchors on the conversion date, so that day's rates and address apply. A free trial invoiced at 0.00 never blocks an early conversion. |

**Credits reverse, charges calculate.** For an upgrade on 16 April, 15 of 30 days are unused (sample rates):

```
                        amount    state 6.5%   city 3.7%    total
credit  old plan 20.00  -10.00        -0.65        -0.37   -11.02   from the April transaction's own levies
charge  new plan 50.00   25.00         1.63         0.93    27.56   quoted on 16 April
                                                  net due    16.54
```

If the customer had moved outside the city before upgrading, the credit would still come out of the city it was
charged for, while the new charge would owe state tax only (net 15.61). A downgrade makes the net negative.

Design choices worth knowing:

- **A change is two-phase, like a sale.** Quoting previews the credits by running the real refund calculation without
  saving it; credit memos are issued only on commit. A failed upgrade payment is an `abandon`, which leaves nothing
  to reverse.
- **Commit is a resumable saga, not a big transaction.** It claims the change (`QUOTED → APPLYING`), commits the new
  charge, issues each credit under one refund key per change, then marks the replaced charges. Every step is
  idempotent, so calling `commit` again finishes a half-done one. Credits are capped at what is still refundable, so
  a goodwill refund issued in between cannot wedge the change.
- **Proration is by calendar day** and rounds once (`amount × unused days / days`), measured against the days the
  charge being credited paid for, so a second change in a period prorates the first change's charge.
- **Billing periods come from the anchor**, not from the previous period: 31 Jan → 28 Feb → 31 Mar.
- **Optimistic concurrency per subscription.** Every ledger write is a compare-and-set on a revision, so two
  concurrent renewals or upgrades cannot both be planned from the same state; at most one change per subscription is
  open, also enforced by a partial unique index.
- **Fail closed.** An unpaid invoice, a period never billed, an item billed twice or a renewal already invoiced in
  advance stops the operation with a typed `SubscriptionException`.

Known limit: a change covers one billing period. A renewal already invoiced in advance has to be voided or credited
first.

## Audit and reconciliation

Two questions come up months after a sale: *what exactly happened to this transaction?* and *does the tax we
charged match what the provider will report?* Both are answered from records, not from current state.

### Audit log

Every quote, commit, void and refund writes an event to `tax_audit_event`: transaction, event type, status before and
after, provider, the tax concerned (the quote's total, or the amount a refund credited), whether it was an estimate,
the refund's sequence and idempotency key, and when. Events hold identifiers and amounts only, never addresses or
request bodies, so the log can be exported without becoming a second copy of customer data.

- **Atomic with the change.** Events are *derived* from the state transition (`AuditEvents`) and written by
  `JdbcTaxTransactionRepository` in the same database transaction as the change. A writer cannot forget to log, and a
  rolled-back change leaves no event. `JdbcAuditLog.append` demands an existing transaction
  (`Propagation.MANDATORY`) to keep it that way. Idempotent replays change nothing, so they log nothing.
- **Append-only.** Triggers reject `UPDATE`, `DELETE` and `TRUNCATE` on audit rows.
- **Tamper-evident.** Triggers stop mistakes, not someone with the table owner's rights, so each event also commits
  to the one before it: `hash = SHA-256(previous hash, event number, every field)` (`AuditChain`). Editing or removing
  an event in the middle breaks the chain from that point on, and `JdbcAuditLog.verify(id)` recomputes it and names
  the first bad event. The test suite does exactly that edit with the triggers disabled and shows it being caught.
  A *truncated tail* is only detectable against a head hash kept somewhere the database owner cannot write
  (a log stream or a write-once bucket); shipping heads there is an operational step, not built here.
- Transactions that predate the migration have no trail until their next change.

### Daily reconciliation

`ReconciliationService` compares, for one provider and one tax point date, the **net tax** (committed minus refunds)
of every committed transaction with the provider's own records, which come from a `ProviderLedger`:

| Mismatch | Meaning |
|----------|---------|
| `AMOUNT_DIFFERS` | Same transaction, same currency, different net tax (beyond the configured tolerance) |
| `CURRENCY_DIFFERS` | Both have it, in different currencies |
| `MISSING_AT_PROVIDER` | We committed it; the provider has no record, so it would go unreported |
| `NOT_COMMITTED_LOCALLY` | The provider has a record we do not count as committed (voided, never committed, unknown) |
| `DUPLICATE_AT_PROVIDER` | The provider holds several records for it, so its tax would be reported twice |

The comparison is a pure function (`Reconciliation.compare`), so the scheduled run, a re-run and a test agree. Each
run is stored (`reconciliation_run`, `_total`, `_mismatch`; append-only) so "what did we know about 12 January,
and when" can be answered; re-running adds a run rather than replacing one. Totals are kept per currency.

**Alerts** (`AlertPolicy`): a missing, unexpected or duplicated record, or a currency disagreement, is always
`CRITICAL` (tax is wrong in kind). An amount difference is `CRITICAL` above `critical-minor-units` of the
transaction's currency and a `WARNING` below it. A difference on an *estimated* quote (see Resilience) is only a
warning, since it is expected until the estimate is reconciled. Alerts go to an `AlertSink`; the default logs them
(`ERROR`/`WARN`, ids and amounts only) and an application can supply a chat or pager sink. A run that cannot complete
raises its own `CRITICAL` alert: silence from the job must never read as "everything matched".

Providers' records arrive however the provider delivers them. `ProviderLedger` is the seam; `InMemoryProviderLedger`
and `ProviderRecordsCsv` (a plain export with `transaction_id,provider_id,currency,net_tax`) cover tests and loading a
downloaded report. Join key: the engine's transaction id, which providers must be given as their document number.

```yaml
tax-engine:
  reconciliation:
    enabled: true                  # needs a ProviderLedger bean; startup fails clearly without one
    cron: "0 30 2 * * *"           # UTC; reconciles the previous day
    tolerance-minor-units: 0       # 0 = exact agreement
    critical-minor-units: 100      # amount differences above one dollar are critical
```

Trade-offs worth discussing:

- **Net tax, not events.** Comparing net tax per transaction is robust to the provider recording a refund as a credit
  document or as an amended original; comparing event streams would not be.
- **A report is a point in time.** A refund issued after the run changes the engine's net tax. The stored run says
  what was true when it ran; the audit log says what changed since.
- **Whole transactions per day are loaded.** Fine for the volumes here; at scale the engine side becomes an SQL
  aggregate by transaction and only mismatching rows are loaded in full.
- **Tolerance is a conscious choice.** Zero by default: a one-cent drift usually means two rounding policies
  disagree, which is a bug to find, not noise to hide.

## HTTP API

The transaction lifecycle and the subscription events are exposed under `/v1`. Interactive docs are at `/swagger-ui.html`, the OpenAPI document at
`/v3/api-docs`.

| Endpoint | Success | Notes |
|----------|---------|-------|
| `POST /v1/transactions` | 201 + `Location` | Quotes tax. Requires `Idempotency-Key`. |
| `GET /v1/transactions/{id}` | 200 | The transaction with its refunds. |
| `POST /v1/transactions/{id}/commit` | 200 | Safe to retry. |
| `POST /v1/transactions/{id}/void` | 200 | Safe to retry; refused once refunds exist. |
| `POST /v1/transactions/{id}/refunds` | 201 | Requires its own `Idempotency-Key`. Body is `{"full": true}` or a currency and lines. |
| `POST /v1/subscriptions/{sid}/invoices` | 201 + `Location` | First invoice or renewal. `Idempotency-Key` is the invoice id. |
| `POST /v1/subscriptions/{sid}/trial-conversion` | 201 + `Location` | Bills period 0 of a cycle anchored on `conversionDate`. |
| `POST /v1/subscriptions/{sid}/changes` | 201 + `Location` | Quotes a mid-cycle change. `Idempotency-Key` is the change id. |
| `POST /v1/subscriptions/{sid}/address-corrections` | 201 + `Location` | Quotes a credit and re-charge, also as a change. |
| `GET /v1/subscriptions/{sid}/changes/{cid}` | 200 | The change with its charge and credits. |
| `POST /v1/subscriptions/{sid}/changes/{cid}/commit` | 200 | Safe to retry; finishes a half-done commit. |
| `POST /v1/subscriptions/{sid}/changes/{cid}/abandon` | 200 | Safe to retry; voids the new charge. |

For subscription calls the `Idempotency-Key` is the billing system's own invoice or change id (1 to 64 characters of
`A-Z a-z 0-9 . _ -`), unique per subscription. Invoices are committed or voided through `/v1/transactions`; changes
through their own `commit` and `abandon`, because they also carry credits. An upgrade on 16 April, after April was
billed and committed:

```bash
curl -s localhost:8080/v1/subscriptions/acct-1/changes \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: upgrade-1' -d '{
    "period": {"start": "2026-04-01", "end": "2026-05-01"},
    "effectiveDate": "2026-04-16",
    "end": ["plan"],
    "start": [{"id": "plan", "taxCode": "SAAS", "unitPrice": "50.00"}],
    "terms": {"currency": "USD", "shipTo": {"line1": "100 Sample Street", "city": "Sampleville",
              "region": "WA", "postalCode": "98000", "country": "US"}}
  }'
```

```bash
curl -s localhost:8080/v1/transactions \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: checkout-42' -d '{
    "currency": "USD",
    "transactionDate": "2026-01-15",
    "lines": [{"id": "seat", "taxCode": "SAAS", "unitPrice": "100.00"}],
    "shipTo": {"line1": "100 Sample Street", "city": "Sampleville",
               "region": "WA", "postalCode": "98000", "country": "US"}
  }'
```

Amounts are decimal **strings** in both directions, so no client parses money into a float, and input is limited to
plain bounded notation (`1e999999999` is a 400, not a very large `BigDecimal`).

Errors are [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details with a stable
`urn:tax-engine:problem:*` type:

| Status | Type | What the client should do |
|--------|------|---------------------------|
| 400 | `invalid-request` | Fix the request. |
| 404 | `transaction-not-found` | Check the id. |
| 409 | `illegal-transition` | Re-read the transaction; its status does not allow this. |
| 409 | `concurrent-update` | Retry (`Retry-After` is set). |
| 404 | `change-not-found` | Check the subscription and change ids. |
| 409 | `already-billed`, `billed-ahead` | An item is already charged for those days; void or credit that first. |
| 409 | `pending-charge` | Commit or void the quoted invoice before changing it. |
| 409 | `change-in-progress` | Commit or abandon the open change first. |
| 409 | `change-closed` | Re-read the change; it can no longer move that way. |
| 422 | `not-billed`, `nothing-to-correct` | There is no standing charge to change. |
| 422 | `billing-mismatch` | Send the currency, pricing mode and period end that were billed. |
| 422 | `idempotency-key-reused` | Use a new key for a new request. |
| 422 | `invalid-refund` | Credit no more than what is left on the line. |
| 422 | `unsupported-address`, `rate-not-available`, `provider-rejected` | Fix the data; retrying will not help. |
| 502 | `provider-invalid-response` | Escalate; the provider's answer failed validation. |
| 503 | `provider-unavailable` | Retry (`Retry-After` is set). No cached estimate was possible. |

The API has no authentication of its own: it is meant to run as an internal service behind a gateway or mesh that
handles caller identity.

## Operations

### Run it

```bash
docker compose up --build     # service on :8080, PostgreSQL 16, WireMock as the remote tax provider
curl localhost:8080/actuator/health
```

Compose selects the Vertex-style adapter (`tax-engine.provider=vertex`) and points it at WireMock, which answers one
synthetic quote (a single `seat` line, as in the example above) after 25 ms. Without compose the default provider is
the in-process sample rule table. The credentials in `docker-compose.yml` are placeholders for the stub.

### Metrics

`/actuator/prometheus` exports Spring's HTTP, JVM and connection-pool metrics plus:

| Metric | Type | Use |
|--------|------|-----|
| `tax.provider.calls` `{provider, outcome}` | timer with histogram | Latency and error rate of each upstream **attempt**, below retries and the circuit breaker. |
| `tax.provider.circuit.state` `{provider, state}` | gauge, one-hot | Alert on `state="open"` being 1. |
| `tax.reconcile.queue.size` | gauge | Estimated quotes still waiting for the provider to confirm them. |

### Load test

[`loadtest/lifecycle.js`](loadtest/lifecycle.js) drives whole checkouts (quote → commit → partial refund) at a
constant arrival rate, so a slow service builds a queue instead of quietly lowering the load. The
[Ops workflow](.github/workflows/ops.yml) runs it against the compose stack on pull requests that touch the service.

One run on a shared GitHub-hosted `ubuntu-latest` runner (2026-12-16), with k6, the service, PostgreSQL and WireMock
all on that one VM: 40 checkouts/s (120 requests/s) for 60 s after a 30 s warm-up, 13,510 checks, 0 failures.

| Endpoint | p50 | p95 | p99 |
|----------|----:|----:|----:|
| Quote (includes the stub's 25 ms) | 27.7 ms | 29.1 ms | **30.9 ms** |
| Commit | 1.4 ms | 1.8 ms | **2.2 ms** |
| Partial refund | 1.8 ms | 2.4 ms | **3.1 ms** |

Read it as "the engine adds a few milliseconds on top of the provider", not as a capacity figure: the rate is
modest, the database starts empty and the runner is shared. To reproduce locally:

```bash
docker compose up --build --detach
mkdir -p loadtest/results && chmod 777 loadtest/results
docker run --rm --network host -v "$PWD/loadtest:/scripts:ro" -v "$PWD/loadtest/results:/results" \
  grafana/k6:0.54.0 run /scripts/lifecycle.js
```

## Modules

| Module | What lives there | Depends on |
|--------|------------------|------------|
| `tax-core` | Domain model (lines, addresses, jurisdictions, quotes, rounding), the provider SPI, the transaction lifecycle, the subscription rules, the resilience decorators, and the audit chain and reconciliation logic. Plain Kotlin in explicit-API mode. | Kotlin stdlib only |
| `tax-provider-vertex` | `VertexTaxProvider`: the Vertex-style REST adapter, its wire model, token cache and WireMock tests. | `tax-core`, Jackson, JDK `HttpClient` |
| `tax-service` | Spring Boot app: transaction lifecycle and subscription services, PostgreSQL persistence (Flyway, `JdbcClient`), provider and resilience wiring, the scheduled reconcile job, the audit log and daily reconciliation, the HTTP API and metrics. | `tax-core`, `tax-provider-vertex`, Spring Boot, PostgreSQL |

`tax-core` staying framework-free is enforced, not just intended: its `verifyFrameworkFree` task (part of
`check`) fails the build if any `org.springframework` artifact reaches its runtime classpath. Provider adapters and
the tax math can then be unit-tested in milliseconds and reused outside Spring.

## Build and run

Requires JDK 21 and Docker (the `tax-service` tests start PostgreSQL with Testcontainers). The Gradle wrapper
downloads everything else.

```bash
./gradlew build                       # compile, detekt (incl. ktlint rules), unit + Spring + PostgreSQL tests
./gradlew :tax-service:bootTestRun    # start the service with a throwaway PostgreSQL container
curl localhost:8080/actuator/health
```

To run against your own database instead, set `TAX_DB_URL`, `TAX_DB_USERNAME` and `TAX_DB_PASSWORD` and use
`./gradlew :tax-service:bootRun`; Flyway migrates the schema on startup.

Of the actuator endpoints, only `health` (with Kubernetes-style `liveness`/`readiness` groups), `info` and `prometheus` are exposed; tests
assert that `env`, `beans` and `configprops` stay closed.

## Tooling

- **Kotlin 2.1** on **Java 21**, `-Werror` and `-Xjsr305=strict` so Spring's nullability annotations are enforced.
- **Spring Boot 3.5**, imported as a native Gradle `platform()` BOM rather than the dependency-management plugin,
  so version alignment never leaks into detekt's isolated classpath.
- **JUnit 5 + Kotest**: Kotest specs (including property-based tests) for `tax-core`, JUnit 5 with Spring's test
  support for `tax-service`, both on the JUnit Platform.
- **WireMock** (standalone jar, so its Jetty and Jackson stay shaded) stubs the remote provider in
  `tax-provider-vertex`'s tests.
- **PostgreSQL + Flyway** for transactions, with **Testcontainers** (`@ServiceConnection`) so tests use the real
  database engine and migrations rather than an in-memory stand-in.
- **detekt** with the ktlint formatting rules; zero issues allowed. Overrides live in
  [`config/detekt/detekt.yml`](config/detekt/detekt.yml), each with its reason.
- **GitHub Actions** runs `./gradlew build` on every push and pull request.
