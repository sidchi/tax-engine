# Vertex-style stub fixtures

Request and response bodies for the WireMock stub the adapter is tested against. They follow the *shape* of the
public Vertex O Series REST v2 documentation (sale message types, destination vs. administrative destination,
per-jurisdiction tax detail) and nothing more.

**Every value is synthetic.** Addresses, company codes, jurisdiction ids and names, and rates are invented samples,
not real tax data, and no fixture was captured from a real provider.

| File | What it pins |
|------|--------------|
| `request-wa-quotation.json` | The exact body sent for a US tax-exclusive quotation: discount applied before tax, fractional cents rounded, product codes mapped to provider classes, ship-to as `destination`. |
| `response-wa-quotation.json` | The stub's answer: state + city levies on SaaS lines, and a training line that is exempt at state level and non-taxable at city level. |
| `request-de-invoice-inclusive.json` | An EU tax-inclusive invoice: bill-to only (`administrativeDestination`), document number, `taxIncludedIndicator`, and a sub-code (`DIGITAL.EBOOK`) mapped through its parent. |
