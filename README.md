# tax-engine

[![CI](https://github.com/sidchi/tax-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/sidchi/tax-engine/actions/workflows/ci.yml)

A sales tax and VAT service for subscription commerce, written in Kotlin on Spring Boot 3. It calculates tax through
pluggable providers, manages the **quote → commit → void/refund** lifecycle, and stays correct when a provider is slow
or down.

> **Sample data only.** Provider integrations run against local stubs built from public documentation concepts.
> Every rate, address and jurisdiction in this repo is a synthetic or clearly labeled sample, not authoritative tax
> data, and there are no real provider credentials anywhere.

> **Status:** domain model, quote math, the provider SPI and an in-house rule-table provider in `tax-core`, plus a
> Vertex-style adapter tested against a WireMock stub. The transaction lifecycle is next. See
> [ROADMAP.md](ROADMAP.md).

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

## Planned architecture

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

## Modules

| Module | What lives there | Depends on |
|--------|------------------|------------|
| `tax-core` | Domain model (lines, addresses, jurisdictions, quotes, rounding) and the provider SPI. Plain Kotlin in explicit-API mode. | Kotlin stdlib only |
| `tax-provider-vertex` | `VertexTaxProvider`: the Vertex-style REST adapter, its wire model, token cache and WireMock tests. | `tax-core`, Jackson, JDK `HttpClient` |
| `tax-service` | Spring Boot app: HTTP API, transaction lifecycle, persistence, provider wiring, resilience, metrics. | `tax-core`, Spring Boot |

`tax-core` staying framework-free is enforced, not just intended: its `verifyFrameworkFree` task (part of
`check`) fails the build if any `org.springframework` artifact reaches its runtime classpath. Provider adapters and
the tax math can then be unit-tested in milliseconds and reused outside Spring.

## Build and run

Requires JDK 21. The Gradle wrapper downloads everything else.

```bash
./gradlew build                   # compile, detekt (incl. ktlint rules), unit + Spring tests
./gradlew :tax-service:bootRun    # start the service on http://localhost:8080
curl localhost:8080/actuator/health
```

Only `health` (with Kubernetes-style `liveness`/`readiness` groups) and `info` are exposed over HTTP; tests
assert that `env`, `beans` and `configprops` stay closed.

## Tooling

- **Kotlin 2.1** on **Java 21**, `-Werror` and `-Xjsr305=strict` so Spring's nullability annotations are enforced.
- **Spring Boot 3.5**, imported as a native Gradle `platform()` BOM rather than the dependency-management plugin,
  so version alignment never leaks into detekt's isolated classpath.
- **JUnit 5 + Kotest**: Kotest specs (including property-based tests) for `tax-core`, JUnit 5 with Spring's test
  support for `tax-service`, both on the JUnit Platform.
- **WireMock** (standalone jar, so its Jetty and Jackson stay shaded) stubs the remote provider in
  `tax-provider-vertex`'s tests.
- **detekt** with the ktlint formatting rules; zero issues allowed. Overrides live in
  [`config/detekt/detekt.yml`](config/detekt/detekt.yml), each with its reason.
- **GitHub Actions** runs `./gradlew build` on every push and pull request.
