-- F11 — Bảng theo dõi phiên upload chia khúc trực tiếp lên Cloudflare R2
-- Dùng TIMESTAMP WITH TIME ZONE để tương thích cả H2 MODE=PostgreSQL và Postgres 16.

CREATE TABLE IF NOT EXISTS uploads (
    id            UUID PRIMARY KEY,
    owner_id      BIGINT REFERENCES users(id) ON DELETE SET NULL,
    file_name     VARCHAR(255) NOT NULL,
    file_size     BIGINT       NOT NULL,
    content_type  VARCHAR(100) NOT NULL,
    fingerprint   VARCHAR(64)  NOT NULL,
    r2_key        VARCHAR(500) NOT NULL,
    r2_upload_id  VARCHAR(255) NOT NULL,
    part_size     INTEGER      NOT NULL,
    total_parts   INTEGER      NOT NULL,
    status        VARCHAR(20)  NOT NULL DEFAULT 'IN_PROGRESS',
    video_id      BIGINT REFERENCES videos(id) ON DELETE SET NULL,
    job_id        UUID REFERENCES jobs(id) ON DELETE SET NULL,
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_upload_status CHECK (status IN ('IN_PROGRESS', 'COMPLETING', 'COMPLETED', 'ABORTED'))
);

CREATE INDEX IF NOT EXISTS idx_uploads_owner_fp ON uploads(owner_id, fingerprint, status);
CREATE INDEX IF NOT EXISTS idx_uploads_status   ON uploads(status, updated_at);
