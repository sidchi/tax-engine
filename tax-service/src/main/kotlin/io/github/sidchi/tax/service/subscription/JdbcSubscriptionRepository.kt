package io.github.sidchi.tax.service.subscription

import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.subscription.ChangeId
import io.github.sidchi.tax.subscription.ChangeLine
import io.github.sidchi.tax.subscription.ChangeStatus
import io.github.sidchi.tax.subscription.ServicePeriod
import io.github.sidchi.tax.subscription.SubscriptionChange
import io.github.sidchi.tax.subscription.SubscriptionCharge
import io.github.sidchi.tax.subscription.SubscriptionId
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Currency
import java.util.UUID

/** [SubscriptionRepository] on PostgreSQL; the schema is `db/migration/V3__subscription_charges.sql`. */
@Repository
class JdbcSubscriptionRepository(
    private val jdbc: JdbcClient,
    private val clock: Clock,
) : SubscriptionRepository {
    @Transactional(readOnly = true)
    override fun ledger(subscriptionId: SubscriptionId): SubscriptionLedger {
        // The revision is read first: a write landing between these queries makes the ledger stale, never newer.
        val revision = jdbc.sql(SELECT_REVISION).param("id", subscriptionId.value)
            .query(Long::class.javaObjectType).optional().orElse(0L)
        val charges = jdbc.sql(SELECT_CHARGES).param("id", subscriptionId.value)
            .query(RowMapper { rs, _ -> rs.charge(subscriptionId) }).list()
        val open = jdbc.sql(SELECT_OPEN_CHANGE).param("id", subscriptionId.value)
            .query(String::class.java).optional().map { ChangeId(it) }.orElse(null)
        return SubscriptionLedger(subscriptionId, revision, charges, open)
    }

    @Transactional(readOnly = true)
    override fun findChange(subscriptionId: SubscriptionId, changeId: ChangeId): SubscriptionChange? {
        val keys = mapOf("id" to subscriptionId.value, "changeId" to changeId.value)
        val header = jdbc.sql(SELECT_CHANGE).params(keys).query(
            RowMapper { rs, _ ->
                SubscriptionChange(
                    subscriptionId = subscriptionId,
                    changeId = changeId,
                    fingerprint = Fingerprint(rs.getString("request_fingerprint")),
                    status = ChangeStatus.valueOf(rs.getString("status")),
                    effectiveDate = rs.getObject("effective_date", LocalDate::class.java),
                    currency = Currency.getInstance(rs.getString("currency")),
                    chargeTransactionId = rs.getObject("charge_transaction_id", UUID::class.java)
                        ?.let { TransactionId(it) },
                    lines = emptyList(),
                )
            },
        ).optional().orElse(null) ?: return null
        val lines = jdbc.sql(SELECT_CHANGE_LINES).params(keys).query(
            RowMapper { rs, _ ->
                ChangeLine(
                    transactionId = rs.transactionId("transaction_id"),
                    lineId = LineId(rs.getString("line_id")),
                    credit = Money(rs.getBigDecimal("credit_amount"), header.currency),
                )
            },
        ).list()
        return header.copy(lines = lines)
    }

    @Transactional
    override fun record(ledger: SubscriptionLedger, charges: List<SubscriptionCharge>) {
        advance(ledger)
        insert(charges)
    }

    @Transactional
    override fun open(ledger: SubscriptionLedger, change: SubscriptionChange, charges: List<SubscriptionCharge>) {
        advance(ledger)
        insert(charges)
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        jdbc.sql(INSERT_CHANGE)
            .params(
                mapOf(
                    "id" to change.subscriptionId.value,
                    "changeId" to change.changeId.value,
                    "fingerprint" to change.fingerprint.hex,
                    "status" to change.status.name,
                    "effectiveDate" to change.effectiveDate,
                    "currency" to change.currency.currencyCode,
                    "chargeId" to change.chargeTransactionId?.value,
                    "now" to now,
                ),
            )
            .update()
        change.lines.forEachIndexed { position, line ->
            jdbc.sql(INSERT_CHANGE_LINE)
                .param("id", change.subscriptionId.value)
                .param("changeId", change.changeId.value)
                .param("position", position)
                .param("transactionId", line.transactionId.value)
                .param("lineId", line.lineId.value)
                .param("credit", line.credit.amount)
                .update()
        }
    }

    @Transactional
    override fun move(change: SubscriptionChange, from: ChangeStatus, to: ChangeStatus): Boolean =
        jdbc.sql(UPDATE_STATUS)
            .param("id", change.subscriptionId.value)
            .param("changeId", change.changeId.value)
            .param("from", from.name)
            .param("to", to.name)
            .param("now", clock.instant().atOffset(ZoneOffset.UTC))
            .update() == 1

    @Transactional
    override fun complete(change: SubscriptionChange) {
        // Losing this compare-and-set means a concurrent commit already did both steps.
        if (!move(change, ChangeStatus.APPLYING, ChangeStatus.COMMITTED)) return
        change.lines.forEach { line ->
            jdbc.sql(SUPERSEDE)
                .param("date", change.effectiveDate)
                .param("transactionId", line.transactionId.value)
                .param("lineId", line.lineId.value)
                .update()
        }
        jdbc.sql(BUMP_REVISION).param("id", change.subscriptionId.value).update()
    }

    /** Compare-and-set on the revision; the row lock it takes serializes concurrent writers until commit. */
    private fun advance(ledger: SubscriptionLedger) {
        jdbc.sql(ENSURE_LEDGER).param("id", ledger.subscriptionId.value).update()
        val advanced = jdbc.sql(ADVANCE_REVISION)
            .param("id", ledger.subscriptionId.value)
            .param("revision", ledger.revision)
            .update()
        if (advanced == 0) {
            throw OptimisticLockingFailureException(
                "Subscription ${ledger.subscriptionId} changed since revision ${ledger.revision}",
            )
        }
    }

    private fun insert(charges: List<SubscriptionCharge>) {
        charges.forEach { charge ->
            jdbc.sql(INSERT_CHARGE)
                .params(
                    mapOf(
                        "transactionId" to charge.transactionId.value,
                        "lineId" to charge.lineId.value,
                        "id" to charge.subscriptionId.value,
                        "taxCode" to charge.taxCode.value,
                        "amount" to charge.amount.amount,
                        "start" to charge.service.start,
                        "end" to charge.service.end,
                    ),
                )
                .update()
        }
    }

    private fun ResultSet.charge(subscriptionId: SubscriptionId) = SubscriptionCharge(
        subscriptionId = subscriptionId,
        transactionId = transactionId("transaction_id"),
        lineId = LineId(getString("line_id")),
        taxCode = ProductTaxCode(getString("tax_code")),
        amount = Money(getBigDecimal("amount"), Currency.getInstance(getString("currency"))),
        service = ServicePeriod(
            getObject("service_start", LocalDate::class.java),
            getObject("service_end", LocalDate::class.java),
        ),
        supersededOn = getObject("superseded_on", LocalDate::class.java),
    )

    private fun ResultSet.transactionId(column: String) = TransactionId(getObject(column, UUID::class.java))

    private companion object {
        const val SELECT_REVISION = "SELECT revision FROM subscription_ledger WHERE subscription_id = :id"

        const val SELECT_CHARGES = """
            SELECT c.transaction_id, c.line_id, c.tax_code, c.amount, t.currency, c.service_start, c.service_end,
                   c.superseded_on
            FROM subscription_charge c JOIN tax_transaction t ON t.id = c.transaction_id
            WHERE c.subscription_id = :id
            ORDER BY c.service_start, t.created_at, c.line_id"""

        const val SELECT_OPEN_CHANGE = """
            SELECT change_id FROM subscription_change
            WHERE subscription_id = :id AND status IN ('QUOTED', 'APPLYING')"""

        const val SELECT_CHANGE = """
            SELECT request_fingerprint, status, effective_date, currency, charge_transaction_id
            FROM subscription_change WHERE subscription_id = :id AND change_id = :changeId"""

        const val SELECT_CHANGE_LINES = """
            SELECT transaction_id, line_id, credit_amount FROM subscription_change_line
            WHERE subscription_id = :id AND change_id = :changeId ORDER BY position"""

        const val ENSURE_LEDGER = """
            INSERT INTO subscription_ledger (subscription_id, revision) VALUES (:id, 0)
            ON CONFLICT (subscription_id) DO NOTHING"""

        const val ADVANCE_REVISION = """
            UPDATE subscription_ledger SET revision = revision + 1
            WHERE subscription_id = :id AND revision = :revision"""

        const val BUMP_REVISION =
            "UPDATE subscription_ledger SET revision = revision + 1 WHERE subscription_id = :id"

        const val INSERT_CHARGE = """
            INSERT INTO subscription_charge (transaction_id, line_id, subscription_id, tax_code, amount,
                                             service_start, service_end)
            VALUES (:transactionId, :lineId, :id, :taxCode, :amount, :start, :end)"""

        const val INSERT_CHANGE = """
            INSERT INTO subscription_change (subscription_id, change_id, request_fingerprint, status, effective_date,
                                             currency, charge_transaction_id, created_at, updated_at)
            VALUES (:id, :changeId, :fingerprint, :status, :effectiveDate, :currency, :chargeId, :now, :now)"""

        const val INSERT_CHANGE_LINE = """
            INSERT INTO subscription_change_line (subscription_id, change_id, position, transaction_id, line_id,
                                                  credit_amount)
            VALUES (:id, :changeId, :position, :transactionId, :lineId, :credit)"""

        const val UPDATE_STATUS = """
            UPDATE subscription_change SET status = :to, updated_at = :now
            WHERE subscription_id = :id AND change_id = :changeId AND status = :from"""

        const val SUPERSEDE = """
            UPDATE subscription_charge SET superseded_on = :date
            WHERE transaction_id = :transactionId AND line_id = :lineId AND superseded_on IS NULL"""
    }
}
