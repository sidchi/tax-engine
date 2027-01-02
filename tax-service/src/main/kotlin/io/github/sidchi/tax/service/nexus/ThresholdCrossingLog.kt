package io.github.sidchi.tax.service.nexus

import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.nexus.ThresholdCrossing
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One stored threshold crossing: the audit record that an obligation to register arose. */
data class RecordedCrossing(
    /** The country. */
    val country: CountryCode,
    /** Country or state. */
    val level: JurisdictionLevel,
    /** The provider's code for the jurisdiction. */
    val code: String,
    /** Its name. */
    val name: String,
    /** Tax point of the sale that crossed the threshold. */
    val asOf: LocalDate,
    /** The transaction that crossed it. */
    val transactionId: TransactionId,
    /** Trailing-twelve-month sales including that transaction. */
    val sales: BigDecimal,
    /** Trailing-twelve-month transaction count including it. */
    val transactionCount: Int,
    /** Currency of [sales]. */
    val currency: String,
    /** When it was recorded. */
    val occurredAt: Instant,
)

/** The append-only record of threshold crossings. */
@Repository
class ThresholdCrossingLog(
    private val jdbc: JdbcClient,
    private val clock: Clock,
) {
    /** Records that [transactionId] caused [crossing], with the threshold as it was configured at the time. */
    fun append(transactionId: TransactionId, crossing: ThresholdCrossing) {
        val rule = crossing.rule
        jdbc.sql(INSERT_CROSSING)
            .params(
                mapOf(
                    "country" to rule.jurisdiction.country.value,
                    "level" to rule.jurisdiction.level.name,
                    "code" to rule.jurisdiction.code,
                    "name" to rule.jurisdiction.name,
                    "asOf" to crossing.asOf,
                    "id" to transactionId.value,
                    "currency" to crossing.activity.sales.currency.currencyCode,
                    "sales" to crossing.activity.sales.amount,
                    "count" to crossing.activity.transactionCount,
                    "thresholdSales" to rule.threshold.salesAmount?.amount,
                    "thresholdCount" to rule.threshold.transactionCount,
                    "inclusive" to rule.threshold.inclusive,
                    "occurredAt" to clock.instant().atOffset(ZoneOffset.UTC),
                ),
            )
            .update()
    }

    /** Every crossing, oldest first. */
    fun findAll(): List<RecordedCrossing> = jdbc.sql(SELECT_CROSSINGS)
        .query { rs, _ ->
            RecordedCrossing(
                country = CountryCode(rs.getString("country")),
                level = JurisdictionLevel.valueOf(rs.getString("jurisdiction_level")),
                code = rs.getString("jurisdiction_code"),
                name = rs.getString("jurisdiction_name"),
                asOf = rs.getObject("as_of", LocalDate::class.java),
                transactionId = TransactionId(rs.getObject("transaction_id", UUID::class.java)),
                sales = rs.getBigDecimal("sales"),
                transactionCount = rs.getInt("transaction_count"),
                currency = rs.getString("currency"),
                occurredAt = rs.getObject("occurred_at", OffsetDateTime::class.java).toInstant(),
            )
        }
        .list()

    private companion object {
        const val INSERT_CROSSING = """
            INSERT INTO nexus_threshold_crossing (country, jurisdiction_level, jurisdiction_code, jurisdiction_name,
                                                  as_of, transaction_id, currency, sales, transaction_count,
                                                  threshold_sales, threshold_count, inclusive, occurred_at)
            VALUES (:country, :level, :code, :name, :asOf, :id, :currency, :sales, :count, :thresholdSales,
                    :thresholdCount, :inclusive, :occurredAt)"""

        const val SELECT_CROSSINGS = """
            SELECT country, jurisdiction_level, jurisdiction_code, jurisdiction_name, as_of, transaction_id, currency,
                   sales, transaction_count, occurred_at
            FROM nexus_threshold_crossing ORDER BY id"""
    }
}
