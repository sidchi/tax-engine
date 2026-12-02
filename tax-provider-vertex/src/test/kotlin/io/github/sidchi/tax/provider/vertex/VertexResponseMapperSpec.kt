package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.calculation.QuoteCalculator
import io.github.sidchi.tax.domain.JurisdictionLevel
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.TaxRate
import io.github.sidchi.tax.domain.TaxRequest
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.vertex.VertexFixtures.line
import io.github.sidchi.tax.provider.vertex.VertexFixtures.usd
import io.github.sidchi.tax.provider.vertex.wire.SupplyResponse
import io.github.sidchi.tax.provider.vertex.wire.VertexJson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/** Response validation and mapping, on hand-written provider responses. All values are synthetic. */
class VertexResponseMapperSpec : FunSpec({
    val mapper = VertexResponseMapper(VertexConfig.DEFAULT_ID)
    val oneLine: TaxRequest = VertexFixtures.waRequest.copy(lines = listOf(line("only-1", "100.00")))
    val twoLines: TaxRequest = VertexFixtures.waRequest.copy(lines = listOf(line("a", "100.00"), line("b", "50.00")))

    fun tax(
        result: String = "TAXABLE",
        type: String = "STATE",
        id: Long = 53,
        rate: String = "0.065",
        calculated: String = "0",
    ) = """{"taxResult":"$result","jurisdiction":{"jurisdictionType":"$type","jurisdictionId":$id,""" +
        """"value":"SAMPLE $type $id"},"effectiveRate":$rate,"calculatedTax":$calculated}"""

    fun item(number: Int, totalTax: String, taxes: List<String>, id: String? = null) =
        """{"lineItemNumber":$number,${id?.let { "\"lineItemId\":\"$it\"," }.orEmpty()}""" +
            """"totalTax":$totalTax,"taxes":[${taxes.joinToString(",")}]}"""

    fun response(vararg items: String): SupplyResponse = VertexJson.mapper.readValue(
        """{"data":{"totalTax":0,"lineItems":[${items.joinToString(",")}]}}""",
        SupplyResponse::class.java,
    )

    fun rates(request: TaxRequest, response: SupplyResponse) =
        mapper.rates(request, mapper.resultsByLine(request, response))

    fun invalid(block: () -> Unit) = shouldThrow<TaxProviderException.InvalidResponse>(block)

    test("drops exempt and non-taxable detail but keeps a zero-rated levy, which still gets reported") {
        val detail = listOf(
            tax(result = "EXEMPT", type = "STATE", rate = "0"),
            tax(result = "NONTAXABLE", type = "CITY", id = 990001, rate = "0"),
            tax(result = "TAXABLE", type = "TRANSIT_DISTRICT", id = 770001, rate = "0"),
        )

        val levies = rates(oneLine, response(item(1, "0", detail))).getValue(LineId("only-1"))

        levies.map { it.jurisdiction.code to it.rate } shouldContainExactly listOf("770001" to TaxRate.ZERO)
    }

    test("combines several impositions by one jurisdiction into one levy with the summed rate") {
        val detail = listOf(tax(rate = "0.065", calculated = "6.50"), tax(rate = "0.01", calculated = "1.00"))

        val levy = rates(oneLine, response(item(1, "7.50", detail))).getValue(LineId("only-1")).single()

        levy.rate shouldBe TaxRate.ofPercent("7.5")
        levy.jurisdiction.level shouldBe JurisdictionLevel.STATE
        levy.jurisdiction.name shouldBe "SAMPLE STATE 53"
        levy.jurisdiction.country shouldBe VertexFixtures.waAddress.country
    }

    test("maps provider jurisdiction types onto the engine's levels; special-purpose types are districts") {
        val detail = listOf(
            tax(type = "COUNTRY", id = 1, rate = "0.01"),
            tax(type = "PROVINCE", id = 2, rate = "0.01"),
            tax(type = "parish", id = 3, rate = "0.01"),
            tax(type = "TOWNSHIP", id = 4, rate = "0.01"),
            tax(type = "STADIUM_DISTRICT", id = 5, rate = "0.01"),
        )

        val levies = rates(oneLine, response(item(1, "5.00", detail))).getValue(LineId("only-1"))

        levies.map { it.jurisdiction.level } shouldContainExactly listOf(
            JurisdictionLevel.COUNTRY,
            JurisdictionLevel.STATE,
            JurisdictionLevel.COUNTY,
            JurisdictionLevel.CITY,
            JurisdictionLevel.DISTRICT,
        )
    }

    test("rejects a tax result it does not know instead of guessing whether it is taxable") {
        val error = invalid { rates(oneLine, response(item(1, "0", listOf(tax(result = "DEFERRED"))))) }

        error.message shouldContain "does not recognize"
    }

    test("requires every request line exactly once, so a dropped line can never become an untaxed line") {
        invalid { rates(twoLines, response(item(1, "0", emptyList()))) }.message shouldContain "[1]"
        invalid { rates(twoLines, response(item(1, "0", emptyList()), item(1, "0", emptyList()))) }
        invalid { rates(twoLines, response(item(1, "0", emptyList()), item(3, "0", emptyList()))) }

        val reordered = rates(twoLines, response(item(2, "0", emptyList()), item(1, "0", emptyList())))
        reordered.keys.toList() shouldContainExactly listOf(LineId("a"), LineId("b"))
    }

    test("rejects a line whose echoed id does not match the line sent under that number") {
        val error = invalid { rates(oneLine, response(item(1, "0", emptyList(), id = "someone-else"))) }

        error.message shouldContain "someone-else"
    }

    test("rejects rates outside 0..1, alone or combined") {
        invalid { rates(oneLine, response(item(1, "0", listOf(tax(rate = "-0.01"))))) }
        invalid { rates(oneLine, response(item(1, "0", listOf(tax(rate = "0.6"), tax(rate = "0.6"))))) }
    }

    test("accepts a provider total within one minor unit per jurisdiction of the recalculation, and nothing more") {
        // 33.33 at 6.5% + 3.6% recalculates to 2.17 + 1.20 = 3.37.
        val request = VertexFixtures.waRequest.copy(lines = listOf(line("only-1", "33.33")))
        val detail = listOf(tax(rate = "0.065"), tax(type = "CITY", id = 990001, rate = "0.036"))

        fun verify(providerTotal: String) {
            val results = mapper.resultsByLine(request, response(item(1, providerTotal, detail)))
            mapper.verify(QuoteCalculator.calculate(request, mapper.rates(request, results)), results)
        }

        verify("3.37")
        verify("3.35")
        verify("3.39")
        invalid { verify("3.40") }.message shouldContain "the provider charged 3.40 but its own rates give 3.37"
    }

    test("a distribute-tax result keeps the provider's split when it adds up to exactly what was charged") {
        val charged = mapOf(LineId("only-1") to usd("10.10"))
        val detail = listOf(
            tax(rate = "0.065", calculated = "6.50"),
            tax(type = "CITY", id = 990001, rate = "0.036", calculated = "3.60"),
        )

        val results = mapper.resultsByLine(oneLine, response(item(1, "10.10", detail)))
        val quote = mapper.distributed(oneLine, results, charged)

        quote.totalTax shouldBe usd("10.10")
        quote.lines.single().jurisdictions.map { it.tax } shouldContainExactly listOf(usd("6.50"), usd("3.60"))
        quote.jurisdictions.map { it.taxableAmount } shouldContainExactly listOf(usd("100.00"), usd("100.00"))
    }

    test("a distribute-tax split that is off by a cent, or splits a cent, is rejected") {
        val charged = mapOf(LineId("only-1") to usd("10.10"))
        fun distribute(state: String, city: String) {
            val detail = listOf(
                tax(rate = "0.065", calculated = state),
                tax(type = "CITY", id = 990001, rate = "0.036", calculated = city),
            )
            mapper.distributed(oneLine, mapper.resultsByLine(oneLine, response(item(1, "10.10", detail))), charged)
        }

        invalid { distribute("6.50", "3.59") }
        invalid { distribute("6.505", "3.595") }
    }
})
