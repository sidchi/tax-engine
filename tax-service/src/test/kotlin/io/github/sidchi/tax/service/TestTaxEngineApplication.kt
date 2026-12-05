package io.github.sidchi.tax.service

import org.springframework.boot.fromApplication
import org.springframework.boot.with

/**
 * Runs the service locally against a PostgreSQL container: `./gradlew :tax-service:bootTestRun` (needs Docker).
 */
fun main(args: Array<String>) {
    @Suppress("SpreadOperator") // runs once at startup; the array copy is irrelevant
    fromApplication<TaxEngineApplication>().with(TestcontainersConfiguration::class).run(*args)
}
