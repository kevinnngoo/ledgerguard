-- Reconciliation: compare simulated external statement records with the internal ledger.
-- Reconciliation NEVER modifies financial records; it only produces findings for people to resolve.

CREATE TABLE reconciliation_runs (
    id                UUID         PRIMARY KEY,
    source_name       VARCHAR(255) NOT NULL,
    account_id        UUID         REFERENCES accounts (id),
    period_from       DATE         NOT NULL,
    period_to         DATE         NOT NULL,
    -- Internal records are read from one REPEATABLE READ snapshot taken at cutoff_at.
    cutoff_at         TIMESTAMPTZ  NOT NULL,
    external_records  INT          NOT NULL CHECK (external_records >= 0),
    internal_records  INT          NOT NULL CHECK (internal_records >= 0),
    matched           INT          NOT NULL CHECK (matched >= 0),
    exceptions        INT          NOT NULL CHECK (exceptions >= 0),
    initiated_by      VARCHAR(64)  NOT NULL,
    correlation_id    VARCHAR(64),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_recon_period CHECK (period_from <= period_to)
);

CREATE INDEX ix_recon_runs_created_at ON reconciliation_runs (created_at DESC);

CREATE TABLE external_transaction_records (
    id                     BIGSERIAL     PRIMARY KEY,
    run_id                 UUID          NOT NULL REFERENCES reconciliation_runs (id),
    row_number             INT           NOT NULL CHECK (row_number > 0),
    external_id            VARCHAR(64)   NOT NULL,
    transaction_reference  VARCHAR(20),
    type                   VARCHAR(12)   NOT NULL CHECK (type IN ('DEPOSIT', 'WITHDRAWAL')),
    amount                 NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    currency               CHAR(3)       NOT NULL,
    value_date             DATE          NOT NULL,
    match_status           VARCHAR(24)   NOT NULL
        CHECK (match_status IN ('MATCHED', 'MATCHED_BY_ATTRIBUTES', 'DISCREPANCY', 'DUPLICATE', 'UNMATCHED')),
    matched_transaction_id UUID          REFERENCES transactions (id),
    CONSTRAINT uq_external_record_row UNIQUE (run_id, row_number)
);

CREATE TABLE reconciliation_exceptions (
    id                  UUID          PRIMARY KEY,
    run_id              UUID          NOT NULL REFERENCES reconciliation_runs (id),
    type                VARCHAR(24)   NOT NULL CHECK (type IN ('MISSING_INTERNAL', 'MISSING_EXTERNAL', 'AMOUNT_MISMATCH',
                                                               'CURRENCY_MISMATCH', 'TYPE_MISMATCH', 'DUPLICATE_EXTERNAL')),
    severity            VARCHAR(8)    NOT NULL CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH')),
    external_record_id  BIGINT        REFERENCES external_transaction_records (id),
    transaction_id      UUID          REFERENCES transactions (id),
    expected_value      VARCHAR(100),
    observed_value      VARCHAR(100),
    difference          NUMERIC(19, 2),
    status              VARCHAR(14)   NOT NULL DEFAULT 'OPEN'
        CHECK (status IN ('OPEN', 'INVESTIGATING', 'RESOLVED', 'DISMISSED')),
    assigned_to         VARCHAR(64),
    resolution_note     VARCHAR(500),
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    resolved_at         TIMESTAMPTZ,
    -- A finding always points at what it is about.
    CONSTRAINT ck_recon_exception_subject CHECK (external_record_id IS NOT NULL OR transaction_id IS NOT NULL),
    -- Closing a finding requires a written justification and a timestamp.
    CONSTRAINT ck_recon_exception_closed CHECK (
        status NOT IN ('RESOLVED', 'DISMISSED') OR (resolution_note IS NOT NULL AND resolved_at IS NOT NULL))
);

CREATE INDEX ix_recon_exceptions_run ON reconciliation_exceptions (run_id);
CREATE INDEX ix_recon_exceptions_open ON reconciliation_exceptions (created_at DESC) WHERE status IN ('OPEN', 'INVESTIGATING');

-- Closed findings stay closed: RESOLVED and DISMISSED are terminal.
CREATE FUNCTION guard_recon_exception_update() RETURNS trigger AS $$
BEGIN
    IF OLD.status IN ('RESOLVED', 'DISMISSED') AND NEW.status IS DISTINCT FROM OLD.status THEN
        RAISE EXCEPTION 'Reconciliation exception % is already %', OLD.id, OLD.status
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF (NEW.run_id, NEW.type, NEW.external_record_id, NEW.transaction_id, NEW.expected_value, NEW.observed_value, NEW.difference)
       IS DISTINCT FROM
       (OLD.run_id, OLD.type, OLD.external_record_id, OLD.transaction_id, OLD.expected_value, OLD.observed_value, OLD.difference) THEN
        RAISE EXCEPTION 'Findings of reconciliation exception % are immutable', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_recon_exceptions_guard_update
    BEFORE UPDATE ON reconciliation_exceptions
    FOR EACH ROW EXECUTE FUNCTION guard_recon_exception_update();

-- Supports matching internal records by posting date.
CREATE INDEX ix_transactions_posted_at ON transactions (posted_at) WHERE type IN ('DEPOSIT', 'WITHDRAWAL');
