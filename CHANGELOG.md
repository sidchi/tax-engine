# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- **Subscription API** (`tax-service`): HTTP endpoints for invoices, trial conversion, mid-cycle changes and address
  corrections, with read, commit and abandon for changes. The `Idempotency-Key` is the billing system's invoice or
  change id.
- **Nexus policy** (`tax-core`, package `nexus`): a `RegistrationTable` with half-open effective dates, economic
  `EconomicThreshold`s (sales amount and/or transaction count, inclusive or exclusive) tested against an idempotent
  `SalesActivityLedger`, a `RegistrationNexusPolicy` that returns a reasoned `NexusDecision`, and a
  `NexusAwareTaxProvider` decorator that recalculates quotes from only the levies the seller collects.
- **Nexus in the service** (`tax-service`, off by default): `tax-engine.nexus.*` configures registrations and
  thresholds; committed sales, voids and refunds feed a PostgreSQL sales ledger in the same database transaction;
  quote responses explain each levy under `nexus`; threshold crossings are recorded, logged, counted and listed at
  `GET /v1/nexus/crossings`. Migration `V5` adds the tables and the sale destination (country and region only).

### Changed

- A change whose currency, pricing mode or period end disagrees with what was billed is now refused with
  `SubscriptionException.Mismatch` (HTTP 422 `billing-mismatch`) instead of an `IllegalArgumentException`.

## [1.0.0]

First complete version, built over ten roadmap items. All data is synthetic; there are no real provider credentials
and no authoritative tax rates.

### Added

- **Domain model** (`tax-core`): exact `Money` and `TaxRate`, taxable lines with discounts, addresses and
  jurisdictions, `TaxQuote` with per-jurisdiction detail, tax-inclusive and tax-exclusive pricing, per-line and
  per-invoice rounding with largest-remainder allocation.
- **Provider SPI** and an in-house `RuleTableProvider` with dated rates, hierarchical product codes and a sample table;
  golden-file tests for the tricky cases.
- **Vertex-style adapter** (`tax-provider-vertex`) modeled on public documentation concepts and tested against a
  WireMock stub.
- **Transaction lifecycle**: quote → commit → void and full or partial refund, idempotency keys with request
  fingerprints, optimistic locking, PostgreSQL persistence with Flyway and append-only documents.
- **Resilience**: per-attempt timeouts, jittered retries within a time budget, a circuit breaker per provider, and a
  fail-closed cached-rate fallback that flags quotes as estimated and reconciles them later.
- **Subscription tax**: renewals, mid-cycle change proration with credits that reverse committed tax, address
  corrections as of the original tax point, trial conversion.
- **Audit and reconciliation**: hash-chained append-only audit log and a daily reconciliation against the provider's
  records with alerting.
- **HTTP API** under `/v1` with OpenAPI docs and RFC 9457 problem details, Prometheus metrics, a Dockerfile, a
  Docker Compose stack (service, PostgreSQL, WireMock) and a k6 load test.
- **Documentation**: architecture diagrams, a design document on the main trade-offs, and a README walkthrough.

### Known limits

- Subscription operations are not exposed over HTTP yet.
- The API has no authentication of its own; it is meant to sit behind a gateway or mesh.
- Nexus is modeled in `tax-core` but not yet applied by `tax-service`; see the
  [design document](docs/DESIGN.md#nexus-deciding-where-the-seller-collects).
