package io.github.sidchi.tax.service.config

import io.github.sidchi.tax.provider.TaxProvider
import io.github.sidchi.tax.provider.ruletable.RuleTableProvider
import io.github.sidchi.tax.provider.ruletable.SampleRuleTable
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.ZoneOffset

/** Default wiring for the engine's collaborators; each bean steps aside when the application defines its own. */
@Configuration(proxyBeanMethods = false)
class TaxEngineConfiguration {
    /**
     * The in-house rule-table provider over the **sample** rule table (illustrative rates, not tax advice). Provider
     * routing and the remote adapters are wired in by later roadmap items.
     */
    @Bean
    @ConditionalOnMissingBean(TaxProvider::class)
    fun taxProvider(): TaxProvider = RuleTableProvider(SampleRuleTable.TABLE)

    /**
     * UTC, truncated to milliseconds: PostgreSQL stores microseconds, so a nanosecond clock would produce timestamps
     * that change when they are saved and read back.
     */
    @Bean
    @ConditionalOnMissingBean(Clock::class)
    fun clock(): Clock = Clock.tickMillis(ZoneOffset.UTC)
}
