-- Subscription tax (roadmap item 7).
--
-- The billing system owns subscriptions. The engine keeps only what it needs to change one correctly later: which
-- transaction line charged which item for which days, and the state of any change in flight.

-- One row per subscription. Every write to its charges bumps the revision with a compare-and-set, so two callers who
-- planned against the same ledger cannot both write.
CREATE TABLE subscription_ledger (
    subscription_id VARCHAR(64) PRIMARY KEY,
    revision        BIGINT      NOT NULL,
    CONSTRAINT ck_subscription_ledger_revision CHECK (revision >= 0)
);

CREATE TABLE subscription_charge (
    transaction_id  UUID        NOT NULL REFERENCES tax_transaction (id),
    line_id         VARCHAR(64) NOT NULL,
    subscription_id VARCHAR(64) NOT NULL REFERENCES subscription_ledger (subscription_id),
    tax_code        VARCHAR(32) NOT NULL,
    -- In the terms the line was priced in (pre-tax or tax-inclusive), in the transaction's currency.
    amount          NUMERIC     NOT NULL,
    service_start   DATE        NOT NULL,
    service_end     DATE        NOT NULL,
    superseded_on   DATE,
    PRIMARY KEY (transaction_id, line_id),
    CONSTRAINT ck_subscription_charge_amount CHECK (amount >= 0),
    CONSTRAINT ck_subscription_charge_service CHECK (service_end > service_start),
    CONSTRAINT ck_subscription_charge_superseded
        CHECK (superseded_on IS NULL OR (superseded_on >= service_start AND superseded_on < service_end))
);

CREATE INDEX ix_subscription_charge_subscription ON subscription_charge (subscription_id, service_end);

CREATE TABLE subscription_change (
    subscription_id       VARCHAR(64) NOT NULL REFERENCES subscription_ledger (subscription_id),
    change_id             VARCHAR(64) NOT NULL,
    request_fingerprint   CHAR(64)    NOT NULL,
    status                VARCHAR(16) NOT NULL,
    effective_date        DATE        NOT NULL,
    currency              CHAR(3)     NOT NULL,
    charge_transaction_id UUID REFERENCES tax_transaction (id),
    created_at            TIMESTAMPTZ NOT NULL,
    updated_at            TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (subscription_id, change_id),
    CONSTRAINT ck_subscription_change_status CHECK (status IN ('QUOTED', 'APPLYING', 'COMMITTED', 'ABANDONED'))
);

-- At most one change in flight per subscription, whatever the application does.
CREATE UNIQUE INDEX uq_subscription_change_open ON subscription_change (subscription_id)
    WHERE status IN ('QUOTED', 'APPLYING');

-- The earlier charges a change replaces, and how much of each it credits back (possibly nothing).
CREATE TABLE subscription_change_line (
    subscription_id VARCHAR(64) NOT NULL,
    change_id       VARCHAR(64) NOT NULL,
    position        INT         NOT NULL,
    transaction_id  UUID        NOT NULL,
    line_id         VARCHAR(64) NOT NULL,
    credit_amount   NUMERIC     NOT NULL,
    PRIMARY KEY (subscription_id, change_id, position),
    CONSTRAINT ck_subscription_change_line_credit CHECK (credit_amount >= 0),
    CONSTRAINT fk_subscription_change_line_change
        FOREIGN KEY (subscription_id, change_id) REFERENCES subscription_change (subscription_id, change_id),
    CONSTRAINT fk_subscription_change_line_charge
        FOREIGN KEY (transaction_id, line_id) REFERENCES subscription_charge (transaction_id, line_id)
);
