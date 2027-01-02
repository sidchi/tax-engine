package io.github.sidchi.tax.service.nexus

import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.nexus.SalesActivity
import io.github.sidchi.tax.nexus.SalesActivityLedger
import io.github.sidchi.tax.nexus.SalesEntry
import io.github.sidchi.tax.service.config.NexusProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Currency

/**
 * The sales ledger on PostgreSQL: append-only rows, deduplicated on the entry key.
 *
 * Unlike the in-memory reference it accepts any currency. Only sales in the threshold currency add to the amount,
 * because the engine does no currency conversion; every sale adds to the transaction count.
 */
@Repository
class JdbcSalesActivityLedger(
    private val jdbc: JdbcClient,
    properties: NexusProperties,
) : SalesActivityLedger {
    private val currency = Currency.getInstance(properties.currency)

    override fun record(entry: SalesEntry): Boolean {
        val params = mapOf(
            "key" to entry.key,
            "country" to entry.jurisdiction.country.value,
            "level" to entry.jurisdiction.level.name,
            "code" to entry.jurisdiction.code,
            "date" to entry.date,
            "currency" to entry.amount.currency.currencyCode,
            "amount" to entry.amount.amount,
            "transactions" to entry.transactions,
        )
        val isNew = jdbc.sql(INSERT_SALE).params(params).update() == 1
        if (!isNew) {
            val identical = jdbc.sql(COUNT_IDENTICAL).params(params).query(Int::class.javaObjectType).single() == 1
            require(identical) { "Entry ${entry.key} was already recorded with different content" }
        }
        return isNew
    }

    override fun trailingTwelveMonths(jurisdiction: Jurisdiction, asOf: LocalDate): SalesActivity =
        jdbc.sql(SELECT_ACTIVITY)
            .params(
                mapOf(
                    "country" to jurisdiction.country.value,
                    "level" to jurisdiction.level.name,
                    "code" to jurisdiction.code,
                    "currency" to currency.currencyCode,
                    "after" to asOf.minusYears(1),
                    "asOf" to asOf,
                ),
            )
            .query { rs, _ ->
                val sales = rs.getBigDecimal("sales") ?: BigDecimal.ZERO
                SalesActivity(Money(sales, currency), rs.getInt("transactions"))
            }
            .single()

    private companion object {
        const val INSERT_SALE = """
            INSERT INTO nexus_sale (entry_key, country, jurisdiction_level, jurisdiction_code, sale_date, currency,
                                    amount, transactions)
            VALUES (:key, :country, :level, :code, :date, :currency, :amount, :transactions)
            ON CONFLICT (entry_key) DO NOTHING"""

        const val COUNT_IDENTICAL = """
            SELECT COUNT(*) FROM nexus_sale
            WHERE entry_key = :key AND country = :country AND jurisdiction_level = :level
              AND jurisdiction_code = :code AND sale_date = :date AND currency = :currency AND amount = :amount
              AND transactions = :transactions"""

        const val SELECT_ACTIVITY = """
            SELECT SUM(amount) FILTER (WHERE currency = :currency) AS sales,
                   COALESCE(SUM(transactions), 0) AS transactions
            FROM nexus_sale
            WHERE country = :country AND jurisdiction_level = :level AND jurisdiction_code = :code
              AND sale_date > :after AND sale_date <= :asOf"""
    }
}
