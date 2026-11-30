-- F07 — Luu tru khoa API AI ma hoa AES-GCM trong bang dung chung provider_secrets
-- Tuong thich ca Postgres (Neon) lan H2 MODE=PostgreSQL.

CREATE TABLE IF NOT EXISTS provider_secrets (
    id              BIGSERIAL PRIMARY KEY,
    provider        VARCHAR(30)  NOT NULL,
    secret_name     VARCHAR(50)  NOT NULL,
    encrypted_value TEXT         NOT NULL,
    key_hint        VARCHAR(30)  NOT NULL,
    metadata_json   TEXT,
    last_tested_at  TIMESTAMP WITH TIME ZONE,
    last_test_ok    BOOLEAN,
    created_by      BIGINT REFERENCES users(id) ON DELETE SET NULL,
    updated_by      BIGINT REFERENCES users(id) ON DELETE SET NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_provider_secret UNIQUE (provider, secret_name)
);

CREATE INDEX IF NOT EXISTS idx_provider_secrets_name ON provider_secrets(secret_name);
