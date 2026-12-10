package io.github.sidchi.tax.subscription

/** The longest id any of the subscription identifiers accepts. */
private const val MAX_ID_LENGTH = 64

/** No `:`, so ids can be joined into idempotency keys without two different pairs producing the same key. */
private val ID = Regex("[A-Za-z0-9._-]{1,$MAX_ID_LENGTH}")

private fun requireId(kind: String, value: String) {
    require(ID.matches(value)) { "$kind must be 1 to $MAX_ID_LENGTH characters of [A-Za-z0-9._-], but was '$value'" }
}

/** The billing system's id for a subscription. */
@JvmInline
public value class SubscriptionId(
    /** The id. */
    public val value: String,
) {
    init {
        requireId("Subscription id", value)
    }

    /** The id itself. */
    override fun toString(): String = value
}

/** The billing system's id for one invoice of a subscription: billing the same invoice twice quotes it once. */
@JvmInline
public value class InvoiceId(
    /** The id. */
    public val value: String,
) {
    init {
        requireId("Invoice id", value)
    }

    /** The id itself. */
    override fun toString(): String = value
}

/** The billing system's id for one mid-cycle change (an upgrade, a cancellation, an address correction). */
@JvmInline
public value class ChangeId(
    /** The id. */
    public val value: String,
) {
    init {
        requireId("Change id", value)
    }

    /** The id itself. */
    override fun toString(): String = value
}
