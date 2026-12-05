package io.github.sidchi.tax.lifecycle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class IdentifiersSpec : FunSpec({
    test("transaction ids round-trip through their text form and are random") {
        val id = TransactionId.random()

        TransactionId.parse(id.toString()) shouldBe id
        TransactionId.random() shouldNotBe id
    }

    test("idempotency keys accept UUIDs and composite keys up to 255 printable ASCII characters") {
        IdempotencyKey("1b4e28ba-2fa1-11d2-883f-0016d3cca427").value.length shouldBe 36
        IdempotencyKey("invoice-123:renewal-4").toString() shouldBe "invoice-123:renewal-4"
        IdempotencyKey("k".repeat(IdempotencyKey.MAX_LENGTH)).value.length shouldBe 255
    }

    test("idempotency keys reject empty, over-long, whitespace and non-ASCII values") {
        listOf("", "k".repeat(256), "has space", "tab\t", "café").forEach {
            shouldThrow<IllegalArgumentException> { IdempotencyKey(it) }
        }
    }
})
