package io.github.sidchi.tax.provider.ruletable

import io.github.sidchi.tax.domain.TaxRate

/**
 * How one jurisdiction treats one kind of product.
 *
 * [ZeroRated] and [Exempt] both mean no tax is charged, but they are not the same thing: a zero-rated sale is taxable
 * at 0% and is reported on the return (it shows up in the quote as a 0% levy), while an exempt sale is outside the tax
 * and does not appear at all. Under EU VAT the difference also decides whether the seller can reclaim input VAT, so a
 * rule table has to keep them apart.
 */
public sealed interface Taxability {
    /** Taxed at the jurisdiction's standard rate in effect on the transaction date. */
    public data object Standard : Taxability

    /** Taxed at a fixed reduced [rate], e.g. reduced VAT on e-books. */
    public data class Reduced(
        /** The reduced rate; zero is not allowed here, use [ZeroRated] instead. */
        public val rate: TaxRate,
    ) : Taxability {
        init {
            require(!rate.isZero) { "A 0% reduced rate is ambiguous; use Taxability.ZeroRated" }
        }
    }

    /** Taxable at 0%: no tax is charged, but the sale is reported to the jurisdiction. */
    public data object ZeroRated : Taxability

    /** Not taxed and not reported by this jurisdiction, e.g. financial services under VAT or SaaS in some states. */
    public data object Exempt : Taxability
}
