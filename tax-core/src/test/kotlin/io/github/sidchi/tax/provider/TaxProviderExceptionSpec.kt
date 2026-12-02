package io.github.sidchi.tax.provider

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.IOException

class TaxProviderExceptionSpec : FunSpec({
    val id = ProviderId("sample-provider")

    test("remote-provider failures name the provider and the reason, and keep the cause") {
        val cause = IOException("connection reset")
        val unavailable = TaxProviderException.Unavailable(id, "timed out after PT5S", cause)

        unavailable.message shouldBe "Provider sample-provider is unavailable: timed out after PT5S"
        unavailable.reason shouldBe "timed out after PT5S"
        unavailable.cause shouldBeSameInstanceAs cause

        TaxProviderException.Rejected(id, "HTTP 400").message shouldBe
            "Provider sample-provider rejected the request: HTTP 400"
        TaxProviderException.InvalidResponse(id, "line 2 is missing").message shouldBe
            "Provider sample-provider returned an unusable response: line 2 is missing"
    }

    test("every failure is handled exhaustively by callers through the sealed hierarchy") {
        fun retryElsewhere(error: TaxProviderException): Boolean = when (error) {
            is TaxProviderException.Unavailable, is TaxProviderException.InvalidResponse -> true
            is TaxProviderException.UnsupportedAddress, is TaxProviderException.RateNotAvailable -> true
            is TaxProviderException.Rejected -> false
        }

        retryElsewhere(TaxProviderException.Unavailable(id, "HTTP 503")) shouldBe true
        retryElsewhere(TaxProviderException.Rejected(id, "HTTP 400")) shouldBe false
    }
})
