plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.detekt)
    `java-library`
}

description = "TaxProvider adapter for a Vertex O Series-style REST API: quotation, invoice and distribute tax."

kotlin {
    // Consumers see only the provider, its config and the product-class mapping; the wire model stays internal.
    explicitApi()
}

dependencies {
    // TaxProvider, TaxRequest and TaxQuote are part of this module's public API.
    api(project(":tax-core"))

    // The Kotlin BOM keeps kotlin-reflect (pulled in by jackson-module-kotlin) on the compiler's version, so no
    // mixed-version runtime jars trigger a warning under -Werror. HTTP is the JDK's java.net.http client.
    implementation(platform(libs.kotlin.bom))
    implementation(platform(libs.jackson.bom))
    implementation(libs.jackson.databind)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.kotlin.reflect)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    // The standalone jar shades Jetty and WireMock's own Jackson, so neither clashes with ours.
    testImplementation(libs.wiremock.standalone)
    testRuntimeOnly(libs.junit.platform.launcher)

    detektPlugins(libs.detekt.formatting)
}
