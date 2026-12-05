-- Tax transactions and their documents (roadmap item 5).
--
-- A transaction is the mutable header: status and optimistic-lock version. The tax itself lives in documents, which
-- are append-only: document 0 is the quote as calculated (and, once committed, as charged); documents 1..n are
-- refund credits. Line and levy rows are normalized rather than stored as JSON so filing and reconciliation can sum
-- tax by jurisdiction in SQL.

CREATE TABLE tax_transaction (
    id                  UUID         PRIMARY KEY,
    idempotency_key     VARCHAR(255) NOT NULL,
    request_fingerprint CHAR(64)     NOT NULL,
    provider_id         VARCHAR(32)  NOT NULL,
    status              VARCHAR(20)  NOT NULL,
    currency            CHAR(3)      NOT NULL,
    pricing_mode        VARCHAR(16)  NOT NULL,
    rounding_level      VARCHAR(16)  NOT NULL,
    rounding_mode       VARCHAR(16)  NOT NULL,
    transaction_date    DATE         NOT NULL,
    version             BIGINT       NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_tax_transaction_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ck_tax_transaction_status
        CHECK (status IN ('QUOTED', 'COMMITTED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'VOIDED')),
    CONSTRAINT ck_tax_transaction_pricing_mode CHECK (pricing_mode IN ('TAX_EXCLUSIVE', 'TAX_INCLUSIVE')),
    CONSTRAINT ck_tax_transaction_rounding_level CHECK (rounding_level IN ('PER_LINE', 'PER_INVOICE')),
    CONSTRAINT ck_tax_transaction_version CHECK (version >= 0)
);

-- Filing and reconciliation select committed transactions by tax point date.
CREATE INDEX ix_tax_transaction_status_date ON tax_transaction (status, transaction_date);

CREATE TABLE tax_document (
    transaction_id      UUID         NOT NULL REFERENCES tax_transaction (id),
    document_no         INT          NOT NULL,
    -- Refunds only: the key the refund was requested with and the fingerprint of that request.
    idempotency_key     VARCHAR(255),
    request_fingerprint CHAR(64),
    created_at          TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (transaction_id, document_no),
    CONSTRAINT uq_tax_document_refund_key UNIQUE (transaction_id, idempotency_key),
    CONSTRAINT ck_tax_document_kind CHECK (
        (document_no = 0 AND idempotency_key IS NULL AND request_fingerprint IS NULL)
        OR (document_no > 0 AND idempotency_key IS NOT NULL AND request_fingerprint IS NOT NULL)
    )
);

CREATE TABLE tax_document_line (
    transaction_id UUID        NOT NULL,
    document_no    INT         NOT NULL,
    line_no        INT         NOT NULL,
    line_id        VARCHAR(64) NOT NULL,
    -- Unconstrained NUMERIC keeps the exact scale the domain produced (2 for USD, 0 for JPY, 3 for KWD).
    taxable_amount NUMERIC     NOT NULL,
    PRIMARY KEY (transaction_id, document_no, line_no),
    CONSTRAINT uq_tax_document_line_id UNIQUE (transaction_id, document_no, line_id),
    CONSTRAINT fk_tax_document_line_document
        FOREIGN KEY (transaction_id, document_no) REFERENCES tax_document (transaction_id, document_no)
);

CREATE TABLE tax_document_levy (
    transaction_id     UUID         NOT NULL,
    document_no        INT          NOT NULL,
    line_no            INT          NOT NULL,
    levy_no            INT          NOT NULL,
    country            CHAR(2)      NOT NULL,
    jurisdiction_level VARCHAR(16)  NOT NULL,
    jurisdiction_code  VARCHAR(64)  NOT NULL,
    jurisdiction_name  VARCHAR(255) NOT NULL,
    rate               NUMERIC      NOT NULL,
    taxable_amount     NUMERIC      NOT NULL,
    tax                NUMERIC      NOT NULL,
    PRIMARY KEY (transaction_id, document_no, line_no, levy_no),
    CONSTRAINT ck_tax_document_levy_rate CHECK (rate >= 0 AND rate <= 1),
    CONSTRAINT ck_tax_document_levy_tax CHECK (tax >= 0),
    CONSTRAINT fk_tax_document_levy_line FOREIGN KEY (transaction_id, document_no, line_no)
        REFERENCES tax_document_line (transaction_id, document_no, line_no)
);

-- Tax that was quoted or charged is a record, not state: documents can be added, never changed or removed. A refund
-- is a new document, and a void only changes the transaction's status.
CREATE FUNCTION reject_tax_document_change() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'tax documents are append-only: % on % is not allowed', TG_OP, TG_TABLE_NAME;
END;
$$;

CREATE TRIGGER tax_document_append_only
    BEFORE UPDATE OR DELETE ON tax_document
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();

CREATE TRIGGER tax_document_line_append_only
    BEFORE UPDATE OR DELETE ON tax_document_line
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();

CREATE TRIGGER tax_document_levy_append_only
    BEFORE UPDATE OR DELETE ON tax_document_levy
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();
