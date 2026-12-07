-- Estimated quotes (roadmap item 6).
--
-- While a tax provider is unavailable, the engine can quote from rates it cached from the provider's earlier answers.
-- Such a quote is stored like any other, but flagged: its jurisdictions and rates were never confirmed for this
-- request. The flag is on the transaction header because it describes how document 0 was calculated, and every
-- refund credit reverses that same calculation. It is what makes estimates durable: the in-memory reconcile queue
-- may lose a task on restart, but reconciliation and filing can always find unconfirmed tax with this column.

ALTER TABLE tax_transaction ADD COLUMN estimated BOOLEAN NOT NULL DEFAULT FALSE;

-- Estimates are rare (only during provider outages), so a partial index keeps finding them cheap without indexing
-- every ordinary transaction.
CREATE INDEX ix_tax_transaction_estimated ON tax_transaction (transaction_date) WHERE estimated;
