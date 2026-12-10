package io.github.sidchi.tax.service.subscription

import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.LifecycleException
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.service.lifecycle.TaxTransactionRepository
import io.github.sidchi.tax.service.lifecycle.TransactionService
import io.github.sidchi.tax.subscription.AddressCorrection
import io.github.sidchi.tax.subscription.BillingRequest
import io.github.sidchi.tax.subscription.ChangePlan
import io.github.sidchi.tax.subscription.ChangeQuote
import io.github.sidchi.tax.subscription.ChangeRequest
import io.github.sidchi.tax.subscription.ChangeStatus
import io.github.sidchi.tax.subscription.ChargePosition
import io.github.sidchi.tax.subscription.PlanChange
import io.github.sidchi.tax.subscription.SubscriptionChange
import io.github.sidchi.tax.subscription.SubscriptionCharge
import io.github.sidchi.tax.subscription.SubscriptionException
import io.github.sidchi.tax.subscription.SubscriptionPlanner
import org.springframework.stereotype.Service

/**
 * Quotes tax for subscription events: regular invoices ([bill]) and mid-cycle changes ([quote]).
 *
 * It composes the transaction lifecycle rather than replacing it. An invoice is an ordinary [TaxTransaction] that the
 * caller commits or voids through [TransactionService]; a change is committed through [SubscriptionChangeService]
 * because it also has credits to issue. The rules themselves are in [SubscriptionPlanner].
 */
@Service
class SubscriptionTaxService(
    private val transactions: TransactionService,
    private val transactionRepository: TaxTransactionRepository,
    private val repository: SubscriptionRepository,
    private val changes: SubscriptionChangeService,
) {
    /**
     * Quotes the invoice for one service period: a first invoice, a renewal or a trial conversion. Retrying the same
     * invoice id returns the same transaction.
     *
     * @throws SubscriptionException.AlreadyBilled if another invoice already charges an item for those days.
     * @throws LifecycleException.IdempotencyConflict if the invoice id was used for a different invoice.
     */
    fun bill(request: BillingRequest): TaxTransaction = retryingOnConflict {
        val ledger = repository.ledger(request.subscriptionId)
        val existing = transactionRepository.findByIdempotencyKey(request.idempotencyKey)
        val recorded = ledger.charges.filter { it.transactionId == existing?.id }
        if (recorded.isNotEmpty()) {
            // The fingerprint covers the lines and tax point; the service period is checked here.
            if (recorded.any { it.service != request.period }) {
                throw LifecycleException.IdempotencyConflict(request.idempotencyKey)
            }
            transactions.quote(request.idempotencyKey, request.toTaxRequest())
        } else {
            val overlapping = ledger.charges.filter { it.service.overlaps(request.period) }
            SubscriptionPlanner.requireUnbilled(request, positions(overlapping))
            // If recording fails, the quote stays uncommitted and unreported, and a retry picks it up again.
            val quoted = transactions.quote(request.idempotencyKey, request.toTaxRequest())
            val charges = SubscriptionCharge.of(request.subscriptionId, quoted, request.items, request.period)
            repository.record(ledger, charges)
            quoted
        }
    }

    /**
     * Quotes a mid-cycle change or an address correction: the new charge is quoted and the credits are worked out,
     * but nothing is credited until the change is committed. Retrying the same change id returns the same quote.
     *
     * @throws SubscriptionException if the ledger does not allow the change; see its subclasses.
     */
    fun quote(request: ChangeRequest): ChangeQuote = retryingOnConflict {
        val ledger = repository.ledger(request.subscriptionId)
        val fingerprint = Fingerprint.of(request)
        val existing = repository.findChange(request.subscriptionId, request.changeId)
        if (existing != null) {
            if (existing.fingerprint != fingerprint) throw SubscriptionException.ChangeConflict(request.changeId)
            changes.describe(existing)
        } else {
            ledger.openChangeId?.let {
                throw SubscriptionException.ChangeInProgress(request.subscriptionId, it)
            }
            val plan = plan(request, ledger.charges)
            val charge = plan.charge?.let { transactions.quote(request.chargeKey, it) }
            val change = SubscriptionChange(
                subscriptionId = request.subscriptionId,
                changeId = request.changeId,
                fingerprint = fingerprint,
                status = ChangeStatus.QUOTED,
                effectiveDate = plan.effectiveDate,
                currency = request.terms.currency,
                chargeTransactionId = charge?.id,
                lines = plan.lines,
            )
            val charges = charge?.let {
                SubscriptionCharge.of(request.subscriptionId, it, checkNotNull(plan.charge).lines, plan.chargeService)
            }
            repository.open(ledger, change, charges.orEmpty())
            changes.describe(change)
        }
    }

    private fun plan(request: ChangeRequest, charges: List<SubscriptionCharge>): ChangePlan = when (request) {
        is PlanChange -> SubscriptionPlanner.planChange(
            request,
            positions(charges.filter { it.service.end > request.effectiveDate }),
        )
        is AddressCorrection -> SubscriptionPlanner.planCorrection(
            request,
            positions(charges.filter { it.transactionId == request.transactionId }),
        )
    }

    private fun positions(charges: List<SubscriptionCharge>): List<ChargePosition> {
        val loaded = charges.map { it.transactionId }.distinct().associateWith(transactions::find)
        return charges.map { ChargePosition(it, loaded.getValue(it.transactionId)) }
    }
}
