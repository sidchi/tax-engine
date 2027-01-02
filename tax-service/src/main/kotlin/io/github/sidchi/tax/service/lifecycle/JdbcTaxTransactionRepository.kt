package io.github.sidchi.tax.service.lifecycle

import io.github.sidchi.tax.audit.AuditEvents
import io.github.sidchi.tax.domain.CountryCode
import io.github.sidchi.tax.domain.Jurisdiction
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.JurisdictionRate
import io.github.sidchi.tax.domain.JurisdictionTax
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.LineTax
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.domain.PricingMode
import io.github.sidchi.tax.domain.RoundingLevel
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.domain.TaxQuote
import io.github.sidchi.tax.domain.TaxRate
import io.github.sidchi.tax.lifecycle.Fingerprint
import io.github.sidchi.tax.lifecycle.IdempotencyKey
import io.github.sidchi.tax.lifecycle.TaxRefund
import io.github.sidchi.tax.lifecycle.TaxTransaction
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.lifecycle.TransactionStatus
import io.github.sidchi.tax.nexus.NexusAssessment
import io.github.sidchi.tax.nexus.NexusDecision
import io.github.sidchi.tax.nexus.Obligation
import io.github.sidchi.tax.nexus.SaleDestination
import io.github.sidchi.tax.nexus.SalesEntries
import io.github.sidchi.tax.provider.ProviderId
import io.github.sidchi.tax.service.audit.JdbcAuditLog
import io.github.sidchi.tax.service.nexus.NexusRecorder
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Currency
import java.util.UUID

/**
 * [TaxTransactionRepository] on PostgreSQL with Spring's [JdbcClient]; the schema is in `db/migration`.
 *
 * Plain SQL instead of JPA: the aggregate is immutable and documents are append-only, so there is no dirty
 * checking to gain, and the exact statements (an `ON CONFLICT` insert, a version-guarded update) are the point.
 *
 * Every write also appends its audit events ([AuditEvents]) to the [JdbcAuditLog] inside the same database
 * transaction, so nothing can change a transaction without leaving a record, and a rolled-back change leaves none.
 * The sales ledger that economic nexus is tested against ([NexusRecorder]) is fed the same way.
 */
@Repository
class JdbcTaxTransactionRepository(
    private val jdbc: JdbcClient,
    private val audit: JdbcAuditLog,
    private val nexus: NexusRecorder,
) : TaxTransactionRepository {
    @Transactional(readOnly = true)
    override fun findById(id: TransactionId): TaxTransaction? =
        jdbc.sql("$SELECT_HEADER WHERE id = :value").param("value", id.value).query(headerMapper).optional()
            .map(::load).orElse(null)

    @Transactional(readOnly = true)
    override fun findByIdempotencyKey(key: IdempotencyKey): TaxTransaction? =
        jdbc.sql("$SELECT_HEADER WHERE idempotency_key = :value").param("value", key.value).query(headerMapper)
            .optional().map(::load).orElse(null)

    @Transactional(readOnly = true)
    override fun findCommittedByTransactionDate(date: LocalDate): List<TaxTransaction> =
        jdbc.sql(SELECT_COMMITTED_ON_DATE)
            .param("date", date)
            .query(headerMapper)
            .list()
            .map { load(it) }

    @Transactional
    override fun insert(transaction: TaxTransaction): Boolean {
        val quote = transaction.quote
        val inserted = jdbc.sql(INSERT_HEADER)
            .params(
                mapOf(
                    "id" to transaction.id.value,
                    "key" to transaction.idempotencyKey.value,
                    "fingerprint" to transaction.fingerprint.hex,
                    "provider" to transaction.providerId.value,
                    "status" to transaction.status.name,
                    "currency" to quote.currency.currencyCode,
                    "pricingMode" to quote.pricingMode.name,
                    "roundingLevel" to quote.rounding.level.name,
                    "roundingMode" to quote.rounding.mode.name,
                    "estimated" to quote.estimated,
                    "transactionDate" to transaction.transactionDate,
                    "version" to transaction.version,
                    "createdAt" to transaction.createdAt.toTimestamp(),
                    "updatedAt" to transaction.updatedAt.toTimestamp(),
                    "country" to transaction.nexus?.destination?.country?.value,
                    "region" to transaction.nexus?.destination?.region,
                ),
            )
            .update()
        if (inserted == 1) {
            jdbc.sql(INSERT_QUOTE_DOCUMENT)
                .param("id", transaction.id.value)
                .param("createdAt", transaction.createdAt.toTimestamp())
                .update()
            insertLines(transaction.id, QUOTE_DOCUMENT, quote)
            transaction.refunds.forEach { insertRefund(transaction.id, it) }
            insertDecisions(transaction.id, transaction.nexus?.decisions.orEmpty())
            audit.append(AuditEvents.onInsert(transaction))
            nexus.record(transaction.id, SalesEntries.onInsert(transaction))
        }
        return inserted == 1
    }

    @Transactional
    override fun update(transaction: TaxTransaction): TaxTransaction {
        // Locks the row, so the status read here is the one the guarded update below replaces.
        val previousStatus = jdbc.sql(SELECT_STATUS_FOR_UPDATE).param("id", transaction.id.value)
            .query(String::class.java).optional().map { TransactionStatus.valueOf(it) }
        val updated = jdbc.sql(UPDATE_HEADER)
            .param("id", transaction.id.value)
            .param("status", transaction.status.name)
            .param("updatedAt", transaction.updatedAt.toTimestamp())
            .param("version", transaction.version)
            .update()
        if (updated == 0) {
            throw OptimisticLockingFailureException(
                "Tax transaction ${transaction.id} was changed since version ${transaction.version}, or does not exist",
            )
        }
        val storedRefunds = jdbc.sql(COUNT_REFUNDS).param("id", transaction.id.value)
            .query(Long::class.javaObjectType).single()
            .toInt()
        check(storedRefunds <= transaction.refunds.size) {
            "Tax transaction ${transaction.id} has $storedRefunds stored refunds, more than the " +
                "${transaction.refunds.size} being saved"
        }
        val newRefunds = transaction.refunds.drop(storedRefunds)
        newRefunds.forEach { insertRefund(transaction.id, it) }
        val previous = previousStatus.orElseThrow()
        audit.append(AuditEvents.onUpdate(previous, transaction, newRefunds))
        nexus.record(transaction.id, SalesEntries.onUpdate(previous, transaction, newRefunds))
        return transaction.copy(version = transaction.version + 1)
    }

    private fun insertDecisions(id: TransactionId, decisions: List<NexusDecision>) {
        decisions.forEachIndexed { decisionNo, decision ->
            val jurisdiction = decision.jurisdiction
            jdbc.sql(INSERT_DECISION)
                .params(
                    mapOf(
                        "id" to id.value,
                        "decisionNo" to decisionNo,
                        "country" to jurisdiction.country.value,
                        "level" to jurisdiction.level.name,
                        "code" to jurisdiction.code,
                        "name" to jurisdiction.name,
                        "obligation" to decision.obligation.name,
                    ),
                )
                .update()
        }
    }

    private fun insertRefund(id: TransactionId, refund: TaxRefund) {
        jdbc.sql(INSERT_REFUND_DOCUMENT)
            .param("id", id.value)
            .param("documentNo", refund.sequence)
            .param("key", refund.idempotencyKey.value)
            .param("fingerprint", refund.fingerprint.hex)
            .param("createdAt", refund.createdAt.toTimestamp())
            .update()
        insertLines(id, refund.sequence, refund.credit)
    }

    private fun insertLines(id: TransactionId, documentNo: Int, quote: TaxQuote) {
        quote.lines.forEachIndexed { lineNo, line ->
            jdbc.sql(INSERT_LINE)
                .param("id", id.value)
                .param("documentNo", documentNo)
                .param("lineNo", lineNo)
                .param("lineId", line.lineId.value)
                .param("taxable", line.taxableAmount.amount)
                .update()
            line.jurisdictions.forEachIndexed { levyNo, levy ->
                val jurisdiction = levy.levy.jurisdiction
                jdbc.sql(INSERT_LEVY)
                    .params(
                        mapOf(
                            "id" to id.value,
                            "documentNo" to documentNo,
                            "lineNo" to lineNo,
                            "levyNo" to levyNo,
                            "country" to jurisdiction.country.value,
                            "level" to jurisdiction.level.name,
                            "code" to jurisdiction.code,
                            "name" to jurisdiction.name,
                            "rate" to levy.levy.rate.fraction,
                            "taxable" to levy.taxableAmount.amount,
                            "tax" to levy.tax.amount,
                        ),
                    )
                    .update()
            }
        }
    }

    /** Reassembles the aggregate from its header and documents; quotes are rebuilt exactly as the domain built them. */
    private fun load(header: Header): TaxTransaction {
        val id = header.id.value
        val documents = jdbc.sql(SELECT_DOCUMENTS).param("id", id).query(documentMapper).list()
        val lines = jdbc.sql(SELECT_LINES).param("id", id).query(lineMapper).list().groupBy { it.documentNo }
        val levies = jdbc.sql(SELECT_LEVIES).param("id", id).query(levyMapper).list()
            .groupBy { it.documentNo to it.lineNo }

        fun quote(documentNo: Int): TaxQuote {
            val lineTaxes = lines[documentNo].orEmpty().map { line ->
                val jurisdictions = levies[documentNo to line.lineNo].orEmpty()
                    .map { it.toJurisdictionTax(header.currency) }
                LineTax(LineId(line.lineId), Money(line.taxable, header.currency), jurisdictions)
            }
            return TaxQuote.fromLines(header.currency, header.pricingMode, header.rounding, lineTaxes, header.estimated)
        }

        val refunds = documents.filter { it.documentNo != QUOTE_DOCUMENT }.map {
            TaxRefund(
                sequence = it.documentNo,
                idempotencyKey = IdempotencyKey(checkNotNull(it.idempotencyKey)),
                fingerprint = Fingerprint(checkNotNull(it.fingerprint)),
                credit = quote(it.documentNo),
                createdAt = it.createdAt,
            )
        }
        return TaxTransaction(
            id = header.id,
            idempotencyKey = header.idempotencyKey,
            fingerprint = header.fingerprint,
            providerId = header.providerId,
            transactionDate = header.transactionDate,
            quote = quote(QUOTE_DOCUMENT),
            status = header.status,
            refunds = refunds,
            version = header.version,
            createdAt = header.createdAt,
            updatedAt = header.updatedAt,
            nexus = header.destination?.let { destination ->
                NexusAssessment(destination, jdbc.sql(SELECT_DECISIONS).param("id", id).query(decisionMapper).list())
            },
        )
    }

    // Data classes so detekt treats the wide row shapes as records rather than long parameter lists.
    private data class Header(
        val id: TransactionId,
        val idempotencyKey: IdempotencyKey,
        val fingerprint: Fingerprint,
        val providerId: ProviderId,
        val status: TransactionStatus,
        val currency: Currency,
        val pricingMode: PricingMode,
        val rounding: RoundingPolicy,
        val estimated: Boolean,
        val transactionDate: LocalDate,
        val version: Long,
        val createdAt: Instant,
        val updatedAt: Instant,
        val destination: SaleDestination?,
    )

    private class DocumentRow(
        val documentNo: Int,
        val idempotencyKey: String?,
        val fingerprint: String?,
        val createdAt: Instant,
    )

    private class LineRow(val documentNo: Int, val lineNo: Int, val lineId: String, val taxable: BigDecimal)

    private data class LevyRow(
        val documentNo: Int,
        val lineNo: Int,
        val jurisdiction: Jurisdiction,
        val rate: TaxRate,
        val taxable: BigDecimal,
        val tax: BigDecimal,
    ) {
        fun toJurisdictionTax(currency: Currency) =
            JurisdictionTax(JurisdictionRate(jurisdiction, rate), Money(taxable, currency), Money(tax, currency))
    }

    private companion object {
        const val QUOTE_DOCUMENT = 0

        const val SELECT_HEADER = """
            SELECT id, idempotency_key, request_fingerprint, provider_id, status, currency, pricing_mode,
                   rounding_level, rounding_mode, estimated, transaction_date, version, created_at, updated_at,
                   destination_country, destination_region
            FROM tax_transaction"""

        const val INSERT_HEADER = """
            INSERT INTO tax_transaction (id, idempotency_key, request_fingerprint, provider_id, status, currency,
                                         pricing_mode, rounding_level, rounding_mode, estimated, transaction_date,
                                         version, created_at, updated_at, destination_country, destination_region)
            VALUES (:id, :key, :fingerprint, :provider, :status, :currency, :pricingMode, :roundingLevel,
                    :roundingMode, :estimated, :transactionDate, :version, :createdAt, :updatedAt, :country, :region)
            ON CONFLICT (idempotency_key) DO NOTHING"""

        const val SELECT_STATUS_FOR_UPDATE = "SELECT status FROM tax_transaction WHERE id = :id FOR UPDATE"

        // Statuses whose tax counts as charged; keep in step with TransactionStatus.isCommitted.
        const val COMMITTED_STATUSES = "'COMMITTED', 'PARTIALLY_REFUNDED', 'REFUNDED'"

        const val SELECT_COMMITTED_ON_DATE = """
            $SELECT_HEADER
            WHERE transaction_date = :date AND status IN ($COMMITTED_STATUSES)
            ORDER BY created_at, id"""

        const val UPDATE_HEADER = """
            UPDATE tax_transaction SET status = :status, updated_at = :updatedAt, version = version + 1
            WHERE id = :id AND version = :version"""

        const val COUNT_REFUNDS = "SELECT COUNT(*) FROM tax_document WHERE transaction_id = :id AND document_no > 0"

        const val INSERT_QUOTE_DOCUMENT =
            "INSERT INTO tax_document (transaction_id, document_no, created_at) VALUES (:id, 0, :createdAt)"

        const val INSERT_REFUND_DOCUMENT = """
            INSERT INTO tax_document (transaction_id, document_no, idempotency_key, request_fingerprint, created_at)
            VALUES (:id, :documentNo, :key, :fingerprint, :createdAt)"""

        const val INSERT_LINE = """
            INSERT INTO tax_document_line (transaction_id, document_no, line_no, line_id, taxable_amount)
            VALUES (:id, :documentNo, :lineNo, :lineId, :taxable)"""

        const val INSERT_LEVY = """
            INSERT INTO tax_document_levy (transaction_id, document_no, line_no, levy_no, country, jurisdiction_level,
                                           jurisdiction_code, jurisdiction_name, rate, taxable_amount, tax)
            VALUES (:id, :documentNo, :lineNo, :levyNo, :country, :level, :code, :name, :rate, :taxable, :tax)"""

        const val SELECT_DOCUMENTS = """
            SELECT document_no, idempotency_key, request_fingerprint, created_at
            FROM tax_document WHERE transaction_id = :id ORDER BY document_no"""

        const val SELECT_LINES = """
            SELECT document_no, line_no, line_id, taxable_amount
            FROM tax_document_line WHERE transaction_id = :id ORDER BY document_no, line_no"""

        const val SELECT_LEVIES = """
            SELECT document_no, line_no, country, jurisdiction_level, jurisdiction_code, jurisdiction_name, rate,
                   taxable_amount, tax
            FROM tax_document_levy WHERE transaction_id = :id ORDER BY document_no, line_no, levy_no"""

        const val INSERT_DECISION = """
            INSERT INTO tax_nexus_decision (transaction_id, decision_no, country, jurisdiction_level,
                                            jurisdiction_code, jurisdiction_name, obligation)
            VALUES (:id, :decisionNo, :country, :level, :code, :name, :obligation)"""

        const val SELECT_DECISIONS = """
            SELECT country, jurisdiction_level, jurisdiction_code, jurisdiction_name, obligation
            FROM tax_nexus_decision WHERE transaction_id = :id ORDER BY decision_no"""

        val decisionMapper = RowMapper { rs, _ ->
            NexusDecision(
                Jurisdiction(
                    country = CountryCode(rs.getString("country")),
                    level = JurisdictionLevel.valueOf(rs.getString("jurisdiction_level")),
                    code = rs.getString("jurisdiction_code"),
                    name = rs.getString("jurisdiction_name"),
                ),
                Obligation.valueOf(rs.getString("obligation")),
            )
        }

        val headerMapper = RowMapper { rs, _ ->
            Header(
                id = TransactionId(rs.getObject("id", UUID::class.java)),
                idempotencyKey = IdempotencyKey(rs.getString("idempotency_key")),
                fingerprint = Fingerprint(rs.getString("request_fingerprint")),
                providerId = ProviderId(rs.getString("provider_id")),
                status = TransactionStatus.valueOf(rs.getString("status")),
                currency = Currency.getInstance(rs.getString("currency")),
                pricingMode = PricingMode.valueOf(rs.getString("pricing_mode")),
                rounding = RoundingPolicy(
                    RoundingLevel.valueOf(rs.getString("rounding_level")),
                    RoundingMode.valueOf(rs.getString("rounding_mode")),
                ),
                estimated = rs.getBoolean("estimated"),
                transactionDate = rs.getObject("transaction_date", LocalDate::class.java),
                version = rs.getLong("version"),
                createdAt = rs.instant("created_at"),
                updatedAt = rs.instant("updated_at"),
                destination = rs.getString("destination_country")?.let {
                    SaleDestination(CountryCode(it), rs.getString("destination_region"))
                },
            )
        }

        val documentMapper = RowMapper { rs, _ ->
            DocumentRow(
                documentNo = rs.getInt("document_no"),
                idempotencyKey = rs.getString("idempotency_key"),
                fingerprint = rs.getString("request_fingerprint"),
                createdAt = rs.instant("created_at"),
            )
        }

        val lineMapper = RowMapper { rs, _ ->
            LineRow(
                documentNo = rs.getInt("document_no"),
                lineNo = rs.getInt("line_no"),
                lineId = rs.getString("line_id"),
                taxable = rs.getBigDecimal("taxable_amount"),
            )
        }

        val levyMapper = RowMapper { rs, _ ->
            LevyRow(
                documentNo = rs.getInt("document_no"),
                lineNo = rs.getInt("line_no"),
                jurisdiction = Jurisdiction(
                    country = CountryCode(rs.getString("country")),
                    level = JurisdictionLevel.valueOf(rs.getString("jurisdiction_level")),
                    code = rs.getString("jurisdiction_code"),
                    name = rs.getString("jurisdiction_name"),
                ),
                rate = TaxRate.ofFraction(rs.getBigDecimal("rate")),
                taxable = rs.getBigDecimal("taxable_amount"),
                tax = rs.getBigDecimal("tax"),
            )
        }

        fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

        fun Instant.toTimestamp(): OffsetDateTime = atOffset(ZoneOffset.UTC)
    }
}
