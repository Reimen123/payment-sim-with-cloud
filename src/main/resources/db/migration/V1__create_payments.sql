-- Flyway migration V1: the payments table.
-- Written in plain SQL that works on both MySQL/Aurora and H2 (MySQL mode).
-- NEVER edit this file after it has been applied somewhere: add V2__..., V3__... instead.
-- Flyway records a checksum of every applied file and refuses to start if one has changed.

CREATE TABLE payments (
    id              VARCHAR(36)  NOT NULL,
    idempotency_key VARCHAR(255) NULL,
    amount_cents    BIGINT       NOT NULL,
    currency        CHAR(3)      NOT NULL,
    acquirer        VARCHAR(32)  NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    latency_ms      BIGINT       NOT NULL,
    created_at      TIMESTAMP(6) NOT NULL,
    debtor_name     VARCHAR(70)  NOT NULL,
    debtor_iban     VARCHAR(34)  NOT NULL,
    creditor_name   VARCHAR(70)  NOT NULL,
    creditor_iban   VARCHAR(34)  NOT NULL,
    reference       VARCHAR(140) NULL,
    value_date      DATE         NOT NULL,
    PRIMARY KEY (id),
    -- A unique key may be NULL many times, but a given key can appear only once:
    -- this is what makes a retried request safe (see PaymentService.process).
    CONSTRAINT uq_payments_idempotency_key UNIQUE (idempotency_key)
);

CREATE INDEX idx_payments_acquirer_created ON payments (acquirer, created_at);
