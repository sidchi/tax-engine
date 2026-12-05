package io.github.sidchi.tax.lifecycle

import java.util.UUID

/** Identifies one tax transaction across its whole quote → commit → void/refund life. */
@JvmInline
public value class TransactionId(
    /** The identifier. */
    public val value: UUID,
) {
    /** The UUID in its canonical text form. */
    override fun toString(): String = value.toString()

    /** Factories. */
    public companion object {
        /** A new random (version 4) id. */
        public fun random(): TransactionId = TransactionId(UUID.randomUUID())

        /** Parses the canonical text form of a UUID. */
        public fun parse(text: String): TransactionId = TransactionId(UUID.fromString(text))
    }
}

/**
 * A client-supplied key that makes a write safe to retry: the same key with the same request returns the original
 * result instead of doing the work twice, and the same key with a *different* request is rejected.
 *
 * Keys are opaque to the engine. They must be 1 to [MAX_LENGTH] printable ASCII characters, which covers UUIDs,
 * ULIDs and `invoice-123:renewal-4`-style composite keys, and keeps them safe to log and index.
 */
@JvmInline
public value class IdempotencyKey(
    /** The key. */
    public val value: String,
) {
    init {
        require(value.length in 1..MAX_LENGTH && value.all { it in PRINTABLE_ASCII }) {
            "Idempotency key must be 1 to $MAX_LENGTH printable ASCII characters"
        }
    }

    /** The key itself. */
    override fun toString(): String = value

    /** Validation rules. */
    public companion object {
        /** Longest accepted key. */
        public const val MAX_LENGTH: Int = 255

        private val PRINTABLE_ASCII = '!'..'~'
    }
}
