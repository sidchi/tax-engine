# Architecture

How the pieces of tax-engine fit together. Detail on each area lives in the [README](../README.md); the reasoning
behind the non-obvious choices is in the [design document](DESIGN.md). Everything here is sample data against local
stubs: no real provider, credentials or authoritative tax rates.

The diagrams are Mermaid, so GitHub renders them inline. Rendered SVG copies, for places that don't, are in
[`images/`](images), next to their `.mmd` sources.

## Components

```mermaid
flowchart TB
    billing["Billing system<br/>checkout · renewal · refund"]

    subgraph service["tax-service (Spring Boot)"]
        api["HTTP API /v1<br/>RFC 9457 errors · OpenAPI"]
        tx["TransactionService<br/>quote → commit → void / refund<br/>idempotency keys"]
        sub["SubscriptionService<br/>charge ledger · proration"]
        audit["Audit log<br/>hash-chained, append-only"]
        recon["Daily reconciliation<br/>+ alerts"]
        rq["Reconcile-later queue<br/>(estimated quotes)"]
        db[("PostgreSQL<br/>Flyway · append-only documents")]
    end

    subgraph core["tax-core (plain Kotlin, no Spring)"]
        fallback["CachedRateFallbackProvider<br/>estimate from cached levies, flagged"]
        resilient["ResilientTaxProvider<br/>timeout · retry w/ jitter · circuit breaker"]
        calc["QuoteCalculator<br/>the only place cents are rounded"]
        spi{{"TaxProvider SPI"}}
    end

    rules["RuleTableProvider<br/>sample rates"]
    vertex["VertexTaxProvider<br/>public-concepts adapter"]
    wiremock["WireMock stub<br/>no real provider"]
    ledger["ProviderLedger<br/>provider's own records"]

    billing -->|REST| api --> tx
    api --> sub --> tx
    tx --> fallback --> resilient --> spi
    spi --> rules
    spi --> vertex --> wiremock
    rules -.-> calc
    vertex -.-> calc
    fallback -.-> calc
    tx --> db
    tx --> audit --> db
    fallback --> rq
    rq -->|re-quote via resilient provider| resilient
    recon --> db
    recon --> ledger
    recon --> audit
```

Three rules shape this picture:

1. **Providers decide rates; the engine decides cents.** Every provider, and the outage fallback, hands its
   per-jurisdiction rates to `QuoteCalculator` (dotted lines). Rounding is therefore identical whichever source
   answered, and a provider's own totals are only ever cross-checked.
2. **`tax-core` has no framework.** Domain, provider SPI, lifecycle rules, resilience decorators and the audit chain
   are plain Kotlin, enforced by the `verifyFrameworkFree` build task. `tax-service` is the only module that knows
   about Spring, JDBC and HTTP.
3. **Resilience is a stack of decorators on the provider SPI.** The transaction service sees one `TaxProvider`; the
   fallback wraps the resilient provider, which wraps the real one. The reconcile queue re-quotes through the
   *resilient* provider, never through the fallback, so an estimate can't confirm itself.

## Transaction lifecycle

```mermaid
stateDiagram-v2
    [*] --> QUOTED: quote (idempotency key)
    QUOTED --> COMMITTED: commit (exactly the quoted tax)
    QUOTED --> VOIDED: void (sale never happened)
    COMMITTED --> VOIDED: void (only while no refund exists)
    COMMITTED --> PARTIALLY_REFUNDED: refund (part)
    COMMITTED --> REFUNDED: refund (all)
    PARTIALLY_REFUNDED --> PARTIALLY_REFUNDED: refund (part)
    PARTIALLY_REFUNDED --> REFUNDED: refund (rest)
    VOIDED --> [*]
    REFUNDED --> [*]
```

A quote is a promise to the customer; a commit is the filing record. Commit never re-quotes, and a refund reverses the
*committed* tax pro rata, so what the customer saw, what was reported and what is credited back always agree.

## When the provider is down

```mermaid
sequenceDiagram
    autonumber
    participant B as Billing
    participant T as TransactionService
    participant F as CachedRateFallback
    participant R as ResilientTaxProvider
    participant P as Provider
    participant Q as Reconcile queue

    B->>T: POST /v1/transactions (Idempotency-Key)
    T->>F: quote(request)
    F->>R: quote(request)
    R->>P: attempt 1 (timeout)
    P--xR: Unavailable
    Note over R: retry only if backoff + a full timeout<br/>fits in the time budget
    R-->>F: Unavailable (or breaker open)
    alt every line has a fresh snapshot from the same tax-point month
        F->>F: recalc with cached levies via QuoteCalculator
        F->>Q: enqueue for re-quote
        F-->>T: quote with estimated = true
        T-->>B: 201 (estimated stored on the transaction)
    else any line without a usable snapshot
        F-->>T: rethrow the original failure
        T-->>B: 503 provider-unavailable + Retry-After
    end
    Note over Q,R: later, provider healthy again
    Q->>R: re-quote
    R->>P: quote
    P-->>R: answer
    Note over Q: Confirmed · Drifted (signed difference) ·<br/>Deferred · Abandoned (reported, never auto-adjusted)
```

The engine only ever degrades to an *estimate it can defend* (fresh, same tax-point month, every line covered), and it
says so on the transaction. Otherwise it fails the checkout, which is cheaper than guessing tax.

## Data and audit

| Concern | Where | How it is protected |
|---------|-------|---------------------|
| What was charged | `tax_document`, `tax_document_line`, `tax_document_levy` | Append-only by database trigger; a correction is a new document |
| Why it changed | `tax_audit_event` | Written in the same database transaction as the change; hash-chained so an edit mid-log is detectable |
| Did we report what the provider holds | `reconciliation_run`, `_total`, `_mismatch` | Append-only; a re-run adds a run rather than replacing one |
| Subscription state | `subscription_ledger`, `subscription_charge`, `subscription_change` | Compare-and-set on a revision; one open change per subscription via a partial unique index |

## Module boundaries

```
tax-core  ◄── tax-provider-vertex ◄── tax-service
(no Spring)   (Jackson, JDK HttpClient)   (Spring Boot, PostgreSQL)
```

Dependencies point one way. A new provider is a new module that depends on `tax-core` and implements `TaxProvider`;
nothing else changes.
