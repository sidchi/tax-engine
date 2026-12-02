package io.github.sidchi.tax.provider.vertex

/**
 * OAuth 2.0 client credentials for the provider's token endpoint.
 *
 * There is no default and no sample secret anywhere in the repo: load real values from the environment or a secret
 * manager at startup. The secret never appears in [toString], so a [VertexConfig] can be logged, or end up in an
 * exception message, without leaking it.
 */
public class ClientCredentials(
    /** The OAuth client id; not secret. */
    public val clientId: String,
    clientSecret: String,
) {
    /** The client secret. Internal so that it is only ever read by the token request. */
    internal val clientSecret: String = clientSecret

    init {
        require(clientId.isNotBlank()) { "OAuth client id must not be blank" }
        require(clientSecret.isNotBlank()) { "OAuth client secret must not be blank" }
    }

    /** The client id with the secret redacted. */
    override fun toString(): String = "ClientCredentials(clientId=$clientId, clientSecret=****)"

    /** Factories. */
    public companion object {
        /** Environment variable read for the client id by default. */
        public const val CLIENT_ID_VARIABLE: String = "VERTEX_CLIENT_ID"

        /** Environment variable read for the client secret by default. */
        public const val CLIENT_SECRET_VARIABLE: String = "VERTEX_CLIENT_SECRET"

        /**
         * Reads the credentials from environment variables, failing fast with the variable's name (never its value)
         * when one is missing. [environment] is injectable for tests.
         */
        public fun fromEnvironment(
            idVariable: String = CLIENT_ID_VARIABLE,
            secretVariable: String = CLIENT_SECRET_VARIABLE,
            environment: (String) -> String? = System::getenv,
        ): ClientCredentials {
            val id = environment(idVariable)
            val secret = environment(secretVariable)
            require(!id.isNullOrBlank()) { "Environment variable $idVariable is not set" }
            require(!secret.isNullOrBlank()) { "Environment variable $secretVariable is not set" }
            return ClientCredentials(id, secret)
        }
    }
}
