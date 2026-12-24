package io.github.sidchi.tax.nexus

import io.github.sidchi.tax.nexus.NexusFixtures.california
import io.github.sidchi.tax.nexus.NexusFixtures.washington
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class RegistrationTableSpec : FunSpec({
    val start = LocalDate.of(2026, 3, 1)
    val end = LocalDate.of(2026, 9, 1)

    test("a registration covers its first day but not its end day") {
        val table = RegistrationTable(listOf(Registration(washington, start, end)))

        table.isRegistered(washington, start.minusDays(1)).shouldBeFalse()
        table.isRegistered(washington, start).shouldBeTrue()
        table.isRegistered(washington, end.minusDays(1)).shouldBeTrue()
        table.isRegistered(washington, end).shouldBeFalse()
    }

    test("an open-ended registration never lapses") {
        val table = RegistrationTable(listOf(Registration(washington, start)))

        table.isRegistered(washington, LocalDate.of(2099, 12, 31)).shouldBeTrue()
    }

    test("registrations are per jurisdiction") {
        val table = RegistrationTable(listOf(Registration(washington, start)))

        table.isRegistered(california, start).shouldBeFalse()
    }

    test("jurisdictions are matched by country, level and code, not by display name") {
        val renamed = washington.copy(name = "State of Washington")
        val table = RegistrationTable(listOf(Registration(renamed, start)))

        table.isRegistered(washington, start).shouldBeTrue()
    }

    test("a replacement that starts the day the previous one ends leaves no gap") {
        val table = RegistrationTable(
            listOf(Registration(washington, end), Registration(washington, start, end)),
        )

        table.isRegistered(washington, end.minusDays(1)).shouldBeTrue()
        table.isRegistered(washington, end).shouldBeTrue()
        table.registrations.map { it.effectiveFrom } shouldBe listOf(start, end)
    }

    test("overlapping registrations in one jurisdiction are rejected") {
        shouldThrow<IllegalArgumentException> {
            RegistrationTable(
                listOf(Registration(washington, start, end), Registration(washington, end.minusDays(1))),
            )
        }
    }

    test("an open-ended registration followed by another is an overlap") {
        shouldThrow<IllegalArgumentException> {
            RegistrationTable(listOf(Registration(washington, start), Registration(washington, end)))
        }
    }

    test("overlap checks do not cross jurisdictions") {
        RegistrationTable(listOf(Registration(washington, start), Registration(california, start)))
            .registrations.size shouldBe 2
    }

    test("an empty or reversed registration is rejected") {
        shouldThrow<IllegalArgumentException> { Registration(washington, start, start) }
        shouldThrow<IllegalArgumentException> { Registration(washington, end, start) }
    }
})
