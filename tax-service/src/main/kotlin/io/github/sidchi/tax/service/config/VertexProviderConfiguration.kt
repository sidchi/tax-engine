package io.github.sidchi.tax.service.config

import io.github.sidchi.tax.domain.ProductTaxCode
import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.vertex.ClientCredentials
import io.github.sidchi.tax.provider.vertex.ProductClassMapping
import io.github.sidchi.tax.provider.vertex.VertexConfig
import io.github.sidchi.tax.provider.vertex.VertexTaxProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.net.URI
import java.time.Clock
import java.time.Duration

/** `tax-engine.vertex.*`: where the Vertex-style provider lives. Credentials are deliberately not properties here. */
@ConfigurationProperties("tax-engine.vertex")
data class VertexProperties(
    /** Scheme, host and port of the provider. */
    val baseUrl: URI,
    /** The seller's company code in the provider. */
    val companyCode: String,
    /** Engine product tax code to provider product class. */
    val productClasses: Map<String, String>,
    /** Transport timeout; keep it below `tax-engine.resilience.timeout`. */
    val requestTimeout: Duration = Duration.ofMillis(DEFAULT_TIMEOUT_MILLIS),
) {
    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 1_500L
    }
}

/** Makes the Vertex-style adapter the upstream provider when `tax-engine.provider=vertex`. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("tax-engine.provider", havingValue = "vertex")
@EnableConfigurationProperties(VertexProperties::class)
class VertexProviderConfiguration {
    /**
     * The adapter, with OAuth credentials read from `VERTEX_CLIENT_ID` and `VERTEX_CLIENT_SECRET`. Startup fails,
     * naming the variable, if either is missing.
     */
    @Bean(TaxEngineConfiguration.UPSTREAM)
    @Qualifier(TaxEngineConfiguration.UPSTREAM)
    fun vertexTaxProvider(properties: VertexProperties, environment: Environment, clock: Clock): TaxProvider =
        VertexTaxProvider(
            VertexConfig(
                baseUrl = properties.baseUrl,
                credentials = ClientCredentials.fromEnvironment(environment = environment::getProperty),
                companyCode = properties.companyCode,
                productClasses = ProductClassMapping(
                    properties.productClasses.mapKeys { (code, _) -> ProductTaxCode(code) },
                ),
                requestTimeout = properties.requestTimeout,
            ),
            clock,
        )
}
