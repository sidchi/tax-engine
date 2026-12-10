package io.github.sidchi.tax.subscription

import io.github.sidchi.tax.SampleData
import io.github.sidchi.tax.domain.Address
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.domain.TaxableLine
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import java.time.Instant
import java.time.LocalDate
import java.util.Currency

/**
 * A subscription on the **sample** rule table. In April 2026 an address in ZIP 980xx owes 6.5% state + 3.7% city,
 * and one in ZIP 992xx the state rate only.
 */
object SubscriptionFixtures {
    val now: Instant = Instant.parse("2026-04-01T00:00:00Z")
    val subscription = SubscriptionId("sub-1")
    val april = ServicePeriod(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 1))
    val midApril: LocalDate = LocalDate.of(2026, 4, 16)
    val plan = LineId("plan")
    val addon = LineId("addon")
    private val provider = RuleTableProvider(SampleRuleTable.TABLE)

    fun terms(address: Address = SampleData.usAddress, pricing: PricingMode = PricingMode.TAX_EXCLUSIVE) =
        SubscriptionTerms(Currency.getInstance("USD"), address, billTo = null, pricingMode = pricing)

    fun item(id: LineId, price: String): TaxableLine = SampleData.line(id.value, price)

    fun committed(request: TaxRequest, key: String = "k"): TaxTransaction = quoted(request, key).commit(now)

    fun quoted(request: TaxRequest, key: String = "k"): TaxTransaction = TaxTransaction.quoted(
        idempotencyKey = IdempotencyKey(key),
        fingerprint = Fingerprint.of(request),
        providerId = provider.id,
        transactionDate = request.transactionDate,
        quote = provider.quote(request),
        now = now,
    )

    /** The charges [transaction] made, paired with it. */
    fun positions(
        transaction: TaxTransaction,
        items: List<TaxableLine>,
        service: ServicePeriod = april,
    ): List<ChargePosition> =
        SubscriptionCharge.of(subscription, transaction, items, service).map { ChargePosition(it, transaction) }

    /** April billed and paid: by default one 20.00 plan (tax 1.30 + 0.74 = 2.04). */
    fun billed(
        items: List<TaxableLine> = listOf(item(plan, "20.00")),
        terms: SubscriptionTerms = terms(),
    ): List<ChargePosition> = positions(committed(terms.taxRequest(april.start, items), "april"), items)

    fun upgrade(
        price: String = "50.00",
        terms: SubscriptionTerms = terms(),
        effective: LocalDate = midApril,
    ) = PlanChange(subscription, ChangeId("up"), terms, april, effective, setOf(plan), listOf(item(plan, price)))
}
