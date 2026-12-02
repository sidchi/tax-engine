rootProject.name = "tax-engine"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

// Framework-free domain and tax logic. Must never depend on Spring.
include(":tax-core")
// TaxProvider adapter for a Vertex O Series-style REST API, tested against WireMock. No Spring.
include(":tax-provider-vertex")
// Spring Boot service: HTTP API, persistence, provider wiring, ops.
include(":tax-service")
