# Roadmap — tax-engine
Sales tax and VAT service for subscription commerce (Kotlin, Spring Boot 3): calculates tax through pluggable providers, manages the quote → commit → void/refund lifecycle, and stays correct when the provider is slow or down. Provider integrations run against local stubs built from public documentation; rates and addresses are synthetic samples, not authoritative tax data. Each item is one PR. The daily pipeline takes the first unchecked item.
- [x] 1. Scaffold: Kotlin 2.x, Spring Boot 3, Gradle (Kotlin DSL), JUnit 5 + Kotest, detekt/ktlint, GitHub Actions CI, README with problem statement and architecture sketch
- [x] 2. Domain model: taxable lines (amount, quantity, discounts, product tax code), ship-to/bill-to addresses and jurisdictions, tax quote with per-jurisdiction detail, BigDecimal money with explicit rounding (per line vs. per invoice), tax-inclusive vs. tax-exclusive pricing
- [x] 3. Provider abstraction + in-house rule-table provider (sample US state/local rates and EU VAT rates), golden-file tests for tricky cases (exemptions, rounding, zero-rated products)
- [x] 4. Vertex-style adapter: client modeled on public O Series concepts (quotation, invoice, distribute tax) against a WireMock stub, request/response mapping tests, no real credentials
- [x] 5. Transaction lifecycle: quote → commit → void and full/partial refund with recalculation, idempotency keys, Postgres persistence with Flyway, state-machine tests
- [x] 6. Resilience: timeouts, retries with backoff, circuit breaker per provider, fallback to cached rates with an "estimated" flag and a reconcile-later queue
- [x] 7. Subscription tax: renewals, mid-cycle upgrade proration and credits, customer address changes, trial-to-paid transitions
- [x] 8. Audit and reconciliation: immutable audit log of every quote/commit/void, daily report comparing committed tax with provider records, mismatch alerts
- [x] 9. API and ops: REST endpoints with OpenAPI docs, Micrometer metrics, Dockerfile, docker-compose (Postgres + WireMock), k6 load test with documented p99
- [x] 10. Polish: architecture diagram, design doc on tax trade-offs (rounding, provider fallback, refund recalculation, nexus), README walkthrough, v1.0 release

## Phase 2

Everything in Phase 1 shipped as v1.0.0. These items go deeper on the gaps the [design document](docs/DESIGN.md) and the
changelog's "Known limits" call out, plus the operational work a production tax service would need next.

- [x] 11. Nexus policy: registration table with effective dates, economic-threshold tracking (trailing-twelve-month sales and transaction counts, idempotent ledger), and a provider decorator that drops levies the seller need not collect, with a recorded reason per jurisdiction
- [ ] 12. Subscription operations over HTTP: renewal, mid-cycle change, address correction and trial conversion endpoints with OpenAPI docs, idempotency keys and MockMvc tests
- [ ] 13. Wire nexus into the service: configuration-driven registrations and thresholds, ledger fed from committed transactions (including refunds), `nexus` explanation in quote responses, audit events for threshold crossings
- [ ] 14. Exemption certificates: customer certificate model (resale, nonprofit, government) with jurisdiction scope and validity dates, applied before the provider call, audited, with expiry handling
- [ ] 15. EU VAT specifics: B2B reverse charge with a stubbed VAT-ID validation service, place-of-supply evidence (two non-conflicting pieces), and One-Stop-Shop reporting totals
- [ ] 16. Authentication and tenancy: OAuth2 resource server with scopes, per-merchant isolation of transactions and idempotency keys, rate limiting, security tests
- [ ] 17. Shadow-mode provider migration: run a candidate provider beside the primary, diff the quotes, expose mismatch metrics and a report, never affect the invoice
- [ ] 18. Performance: JMH benchmarks for the calculator and rule-table lookup, an indexed address matcher, documented before/after numbers
