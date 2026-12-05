package io.github.sidchi.tax.lifecycle

import io.github.sidchi.tax.lifecycle.TransactionStatus.COMMITTED
import io.github.sidchi.tax.lifecycle.TransactionStatus.PARTIALLY_REFUNDED
import io.github.sidchi.tax.lifecycle.TransactionStatus.QUOTED
import io.github.sidchi.tax.lifecycle.TransactionStatus.REFUNDED
import io.github.sidchi.tax.lifecycle.TransactionStatus.VOIDED
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class TransactionStatusSpec : FunSpec({
    // The whole state machine as a table, so a change to it shows up as a one-line diff here.
    val allowed = mapOf(
        QUOTED to setOf(COMMITTED, VOIDED),
        COMMITTED to setOf(VOIDED, PARTIALLY_REFUNDED, REFUNDED),
        PARTIALLY_REFUNDED to setOf(PARTIALLY_REFUNDED, REFUNDED),
        REFUNDED to emptySet(),
        VOIDED to emptySet(),
    )

    test("every transition is allowed or refused exactly as the table says") {
        TransactionStatus.entries.forEach { from ->
            TransactionStatus.entries.forEach { to ->
                withClue("$from -> $to") {
                    from.canTransitionTo(to) shouldBe (to in allowed.getValue(from))
                }
            }
        }
    }

    test("refunded and voided are terminal, everything else is not") {
        TransactionStatus.entries.filter { it.isTerminal } shouldBe listOf(REFUNDED, VOIDED)
    }

    test("tax counts as charged once committed, including after refunds, but never when quoted or voided") {
        TransactionStatus.entries.filter { it.isCommitted } shouldBe listOf(COMMITTED, PARTIALLY_REFUNDED, REFUNDED)
    }
})
