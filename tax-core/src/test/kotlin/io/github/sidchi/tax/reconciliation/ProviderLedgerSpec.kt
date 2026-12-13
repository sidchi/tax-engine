package io.github.sidchi.tax.reconciliation

import io.github.sidchi.tax.SampleData.usd
import io.github.sidchi.tax.domain.Money
import io.github.sidchi.tax.lifecycle.TransactionId
import io.github.sidchi.tax.provider.ProviderId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.LocalDate

class ProviderLedgerSpec : FunSpec({
    val ruleTable = ProviderId("rule-table")
    val vertex = ProviderId("vertex")
    val day = LocalDate.of(2026, 1, 15)

    context("in-memory ledger") {
        test("returns the records for a provider and a date, and nothing else") {
            val ledger = InMemoryProviderLedger()
            val mine = ProviderRecord(TransactionId.random(), ruleTable, usd("1.00"))
            ledger.add(day, mine)
            ledger.add(day, ProviderRecord(TransactionId.random(), vertex, usd("2.00")))
            ledger.add(day.plusDays(1), ProviderRecord(TransactionId.random(), ruleTable, usd("3.00")))

            ledger.records(ruleTable, day) shouldBe listOf(mine)
            ledger.records(ruleTable, day.minusDays(1)).shouldBeEmpty()
        }

        test("addAll keeps order") {
            val ledger = InMemoryProviderLedger()
            val records = List(3) { ProviderRecord(TransactionId.random(), ruleTable, usd("$it.00")) }
            ledger.addAll(day, records)

            ledger.records(ruleTable, day) shouldBe records
        }
    }

    context("CSV export") {
        val id1 = TransactionId.random()
        val id2 = TransactionId.random()

        test("parses a header and records, ignoring blank lines and padding") {
            val csv = """
                transaction_id,provider_id,currency,net_tax
                $id1,rule-table,USD,12.12

                $id2 , rule-table , EUR , 0.50
            """.trimIndent()

            ProviderRecordsCsv.parse(csv) shouldBe listOf(
                ProviderRecord(id1, ruleTable, usd("12.12")),
                ProviderRecord(id2, ruleTable, Money.of("0.5", "EUR")),
            )
        }

        test("a header-only file is an empty ledger") {
            ProviderRecordsCsv.parse("transaction_id,provider_id,currency,net_tax\n").shouldBeEmpty()
        }

        test("a missing or wrong header is rejected") {
            shouldThrow<IllegalArgumentException> { ProviderRecordsCsv.parse("") }
            shouldThrow<IllegalArgumentException> { ProviderRecordsCsv.parse("id,provider,currency,tax\n") }
        }

        test("a malformed line fails the whole file and names the line") {
            val header = "transaction_id,provider_id,currency,net_tax"

            val badAmount = shouldThrow<IllegalArgumentException> {
                ProviderRecordsCsv.parse("$header\n$id1,rule-table,USD,12.12\n$id2,rule-table,USD,twelve")
            }
            val shortLine = shouldThrow<IllegalArgumentException> { ProviderRecordsCsv.parse("$header\n$id1,USD") }
            val badId =
                shouldThrow<IllegalArgumentException> { ProviderRecordsCsv.parse("$header\nnope,rule-table,USD,1") }
            val badCurrency =
                shouldThrow<IllegalArgumentException> { ProviderRecordsCsv.parse("$header\n$id1,rule-table,ZZZ,1") }

            badAmount.message shouldContain "Line 3"
            shortLine.message shouldContain "Line 2"
            badId.message shouldContain "Line 2"
            badCurrency.message shouldContain "Line 2"
        }
    }
})
