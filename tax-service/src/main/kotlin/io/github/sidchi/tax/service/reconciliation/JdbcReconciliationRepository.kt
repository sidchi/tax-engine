package io.github.sidchi.tax.service.reconciliation

import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.reconciliation.CurrencyTotals
import io.github.sidchi.tax.reconciliation.Mismatch
import io.github.sidchi.tax.reconciliation.MismatchKind
import io.github.sidchi.tax.reconciliation.ReconciliationReport
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Currency
import java.util.UUID

/**
 * Keeps every [ReconciliationReport] that is produced, so "what did we know about 12 January, and when" can be
 * answered later. Reports are append-only: reconciling the same provider and date again adds a run rather than
 * replacing one.
 */
@Repository
class JdbcReconciliationRepository(
    private val jdbc: JdbcClient,
) {
    /** Stores [report] as a new run and returns its id. */
    @Transactional
    fun save(report: ReconciliationReport): UUID {
        val runId = UUID.randomUUID()
        jdbc.sql(INSERT_RUN)
            .param("id", runId)
            .param("provider", report.providerId.value)
            .param("taxDate", report.taxDate)
            .param("generatedAt", report.generatedAt.atOffset(ZoneOffset.UTC))
            .param("committedCount", report.committedCount)
            .param("providerCount", report.providerCount)
            .param("matchedCount", report.matchedCount)
            .update()
        report.totals.forEach {
            jdbc.sql(INSERT_TOTAL)
                .param("run", runId)
                .param("currency", it.currency.currencyCode)
                .param("committed", it.committed.amount)
                .param("provider", it.provider.amount)
                .update()
        }
        report.mismatches.forEachIndexed { index, mismatch -> insertMismatch(runId, index + 1, mismatch) }
        return runId
    }

    /** The most recent report for [providerId] and [taxDate], or null if there has been none. */
    @Transactional(readOnly = true)
    fun findLatest(providerId: ProviderId, taxDate: LocalDate): ReconciliationReport? =
        jdbc.sql(SELECT_LATEST_RUN).param("provider", providerId.value).param("taxDate", taxDate)
            .query(runMapper).optional().map { load(it) }.orElse(null)

    private fun insertMismatch(runId: UUID, number: Int, mismatch: Mismatch) {
        jdbc.sql(INSERT_MISMATCH)
            .params(
                mapOf(
                    "run" to runId,
                    "number" to number,
                    "transaction" to mismatch.transactionId.value,
                    "kind" to mismatch.kind.name,
                    "estimated" to mismatch.estimated,
                    "committedCurrency" to mismatch.committedTax?.currency?.currencyCode,
                    "committedTax" to mismatch.committedTax?.amount,
                    "providerCurrency" to mismatch.providerTax?.currency?.currencyCode,
                    "providerTax" to mismatch.providerTax?.amount,
                ),
            )
            .update()
    }

    private fun load(run: Run): ReconciliationReport {
        val totals = jdbc.sql(SELECT_TOTALS).param("run", run.id).query(totalMapper).list()
        val mismatches = jdbc.sql(SELECT_MISMATCHES).param("run", run.id).query(mismatchMapper).list()
        return ReconciliationReport(
            providerId = run.providerId,
            taxDate = run.taxDate,
            generatedAt = run.generatedAt,
            committedCount = run.committedCount,
            providerCount = run.providerCount,
            matchedCount = run.matchedCount,
            mismatches = mismatches,
            totals = totals,
        )
    }

    private data class Run(
        val id: UUID,
        val providerId: ProviderId,
        val taxDate: LocalDate,
        val generatedAt: Instant,
        val committedCount: Int,
        val providerCount: Int,
        val matchedCount: Int,
    )

    private companion object {
        const val INSERT_RUN = """
            INSERT INTO reconciliation_run (id, provider_id, tax_date, generated_at, committed_count, provider_count,
                                            matched_count)
            VALUES (:id, :provider, :taxDate, :generatedAt, :committedCount, :providerCount, :matchedCount)"""

        const val INSERT_TOTAL = """
            INSERT INTO reconciliation_total (run_id, currency, committed_tax, provider_tax)
            VALUES (:run, :currency, :committed, :provider)"""

        const val INSERT_MISMATCH = """
            INSERT INTO reconciliation_mismatch (run_id, mismatch_no, transaction_id, kind, estimated,
                                                 committed_currency, committed_tax, provider_currency, provider_tax)
            VALUES (:run, :number, :transaction, :kind, :estimated, :committedCurrency, :committedTax,
                    :providerCurrency, :providerTax)"""

        const val SELECT_LATEST_RUN = """
            SELECT id, provider_id, tax_date, generated_at, committed_count, provider_count, matched_count
            FROM reconciliation_run
            WHERE provider_id = :provider AND tax_date = :taxDate
            ORDER BY generated_at DESC, id
            LIMIT 1"""

        const val SELECT_TOTALS = """
            SELECT currency, committed_tax, provider_tax FROM reconciliation_total
            WHERE run_id = :run ORDER BY currency"""

        const val SELECT_MISMATCHES = """
            SELECT transaction_id, kind, estimated, committed_currency, committed_tax, provider_currency, provider_tax
            FROM reconciliation_mismatch WHERE run_id = :run ORDER BY mismatch_no"""

        val runMapper = RowMapper { rs, _ ->
            Run(
                id = rs.getObject("id", UUID::class.java),
                providerId = ProviderId(rs.getString("provider_id")),
                taxDate = rs.getObject("tax_date", LocalDate::class.java),
                generatedAt = rs.getObject("generated_at", OffsetDateTime::class.java).toInstant(),
                committedCount = rs.getInt("committed_count"),
                providerCount = rs.getInt("provider_count"),
                matchedCount = rs.getInt("matched_count"),
            )
        }

        val totalMapper = RowMapper { rs, _ ->
            val currency = Currency.getInstance(rs.getString("currency"))
            CurrencyTotals(
                currency = currency,
                committed = Money(rs.getBigDecimal("committed_tax"), currency),
                provider = Money(rs.getBigDecimal("provider_tax"), currency),
            )
        }

        val mismatchMapper = RowMapper { rs, _ ->
            Mismatch(
                transactionId = TransactionId(rs.getObject("transaction_id", UUID::class.java)),
                kind = MismatchKind.valueOf(rs.getString("kind")),
                committedTax = rs.money("committed_currency", "committed_tax"),
                providerTax = rs.money("provider_currency", "provider_tax"),
                estimated = rs.getBoolean("estimated"),
            )
        }

        fun ResultSet.money(currencyColumn: String, amountColumn: String): Money? {
            val code: String? = getString(currencyColumn)
            val amount: BigDecimal? = getBigDecimal(amountColumn)
            return if (code == null || amount == null) null else Money(amount, Currency.getInstance(code))
        }
    }
}
