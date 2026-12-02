package io.github.sidchi.tax.provider.vertex

import io.github.sidchi.tax.domain.Discount
import io.github.sidchi.tax.domain.LineId
import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.domain.RoundingLevel
import io.github.sidchi.tax.domain.RoundingPolicy
import io.github.sidchi.tax.provider.TaxProviderException
import io.github.sidchi.tax.provider.vertex.VertexFixtures.config
import io.github.sidchi.tax.provider.vertex.VertexFixtures.line
import io.github.sidchi.tax.provider.vertex.VertexFixtures.resource
import io.github.sidchi.tax.provider.vertex.VertexFixtures.tree
import io.github.sidchi.tax.provider.vertex.VertexFixtures.usd
import io.github.sidchi.tax.provider.vertex.VertexFixtures.wireTree
import io.github.sidchi.tax.provider.vertex.wire.SaleMessageType
import io.github.sidchi.tax.provider.vertex.wire.VertexJson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.math.BigDecimal
import java.math.RoundingMode

/** Request mapping, pinned against the JSON bodies in `src/test/resources/vertex`. */
class VertexRequestMapperSpec : FunSpec({
    val mapper = VertexRequestMapper(config())

    test("a US quotation sends discounted, rounded line amounts and the ship-to as destination") {
        val body = mapper.toSupplyRequest(VertexFixtures.waRequest, SaleMessageType.QUOTATION)

        wireTree(body) shouldBe tree(resource("request-wa-quotation.json"))
    }

    test("an EU tax-inclusive invoice sends the bill-to, the document number and the tax-included flag") {
        val body = mapper.toSupplyRequest(VertexFixtures.deRequest, SaleMessageType.INVOICE, "INV-SAMPLE-0001")

        wireTree(body) shouldBe tree(resource("request-de-invoice-inclusive.json"))
    }

    test("money goes over the wire in plain notation with its scale, never through a double") {
        val request = VertexFixtures.waRequest.copy(lines = listOf(line("big-1", "1E+2")))
        val json = VertexJson.mapper.writeValueAsString(mapper.toSupplyRequest(request, SaleMessageType.QUOTATION))

        json shouldContain "\"unitPrice\":100"
        json shouldContain "\"extendedPrice\":100.00"
    }

    test("line amounts are rounded with the request's rounding mode, as QuoteCalculator rounds them") {
        // 10.00 less 33.33% is 6.667: the provider must see the same cents the invoice line shows.
        val thirdOff = line("seat-1", "10.00", discounts = listOf(Discount.Percentage(BigDecimal("0.3333"))))

        fun extendedPrice(mode: RoundingMode): BigDecimal {
            val rounding = RoundingPolicy(RoundingLevel.PER_LINE, mode)
            val request = VertexFixtures.waRequest.copy(lines = listOf(thirdOff), rounding = rounding)
            return mapper.toSupplyRequest(request, SaleMessageType.QUOTATION).lineItems.single().extendedPrice
        }

        extendedPrice(RoundingMode.HALF_UP) shouldBe BigDecimal("6.67")
        extendedPrice(RoundingMode.DOWN) shouldBe BigDecimal("6.66")
    }

    test("distribute tax sends the tax already charged on each line") {
        val body = mapper.toSupplyRequest(
            VertexFixtures.waRequest,
            SaleMessageType.DISTRIBUTE_TAX,
            "INV-SAMPLE-0002",
            mapOf(LineId("sub-1") to usd("9.09"), LineId("addon-2") to usd("6.06"), LineId("training-3") to usd("0")),
        )

        body.lineItems.map { it.inputTotalTax } shouldBe
            listOf(BigDecimal("9.09"), BigDecimal("6.06"), BigDecimal("0"))
    }

    test("a product code with no mapped class is rejected before anything is sent") {
        val request = VertexFixtures.waRequest.copy(
            lines = listOf(line("1", "10.00"), line("2", "10.00", taxCode = "HARDWARE.LAPTOP")),
        )

        val error = shouldThrow<TaxProviderException.Rejected> {
            mapper.toSupplyRequest(request, SaleMessageType.QUOTATION)
        }
        error.message shouldContain "HARDWARE.LAPTOP"
    }

    test("product codes map through their most specific mapped ancestor") {
        val mapping = ProductClassMapping(
            mapOf(ProductTaxCode("DIGITAL") to "D", ProductTaxCode("DIGITAL.EBOOK") to "E"),
        )

        mapping.productClassFor(ProductTaxCode("DIGITAL.EBOOK.AUDIO")) shouldBe "E"
        mapping.productClassFor(ProductTaxCode("DIGITAL.MUSIC")) shouldBe "D"
        mapping.productClassFor(ProductTaxCode("DIGITALX")) shouldBe null
    }
})
