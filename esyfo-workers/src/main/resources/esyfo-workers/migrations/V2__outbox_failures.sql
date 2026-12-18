-- Apply to an existing four-state outbox before deploying readers of failure_code.
-- Old workers must be drained before enabling writers of FAILED.
ALTER TABLE outbox
    ADD COLUMN failure_code text,
    DROP CONSTRAINT chk_outbox_status,
    DROP CONSTRAINT chk_outbox_state_metadata;

ALTER TABLE outbox
    ADD CONSTRAINT chk_outbox_status CHECK (status IN ('READY', 'CLAIMED', 'SENT', 'CANCELLED', 'FAILED')),
    ADD CONSTRAINT chk_outbox_state_metadata CHECK (
        (status = 'CLAIMED') = (claim_token IS NOT NULL)
        AND (status = 'CLAIMED') = (lease_until IS NOT NULL)
        AND (status IN ('SENT','CANCELLED','FAILED')) = (completed_at IS NOT NULL)
        AND (status = 'CANCELLED') = (cancellation_reason IS NOT NULL)
        AND (status = 'FAILED') = (failure_code IS NOT NULL)
    ),
    ADD CONSTRAINT chk_outbox_payload_object CHECK (jsonb_typeof(payload) = 'object');

CREATE INDEX IF NOT EXISTS idx_outbox_terminal_retention
    ON outbox (message_type, completed_at) WHERE status IN ('SENT', 'CANCELLED');
CREATE INDEX IF NOT EXISTS idx_outbox_ready_message_type_external_ref
    ON outbox (message_type, external_ref) WHERE status = 'READY';
CREATE INDEX idx_outbox_failed
    ON outbox (message_type, completed_at) WHERE status = 'FAILED';
