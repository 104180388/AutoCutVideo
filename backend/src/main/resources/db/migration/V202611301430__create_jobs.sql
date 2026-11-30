-- F09 — Hàng đợi job bền vững (jobs table)
-- Dùng TIMESTAMP WITH TIME ZONE và chuẩn tương thích cả H2 MODE=PostgreSQL và Postgres 16.

CREATE TABLE IF NOT EXISTS jobs (
    id               UUID PRIMARY KEY,
    type             VARCHAR(30)  NOT NULL,
    status           VARCHAR(20)  NOT NULL DEFAULT 'QUEUED',
    owner_id         BIGINT REFERENCES users(id) ON DELETE SET NULL,
    video_id         BIGINT REFERENCES videos(id) ON DELETE CASCADE,
    priority         SMALLINT     NOT NULL DEFAULT 0,
    payload          JSONB        NOT NULL,
    result           JSONB,
    progress         SMALLINT     NOT NULL DEFAULT 0 CHECK (progress BETWEEN 0 AND 100),
    message          VARCHAR(500),
    error_code       VARCHAR(50),
    error_message    TEXT,
    attempts         SMALLINT     NOT NULL DEFAULT 0,
    max_attempts     SMALLINT     NOT NULL DEFAULT 5,
    cancel_requested BOOLEAN      NOT NULL DEFAULT FALSE,
    run_after        TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    locked_by        VARCHAR(100),
    locked_at        TIMESTAMP WITH TIME ZONE,
    heartbeat_at     TIMESTAMP WITH TIME ZONE,
    started_at       TIMESTAMP WITH TIME ZONE,
    finished_at      TIMESTAMP WITH TIME ZONE,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_jobs_pick          ON jobs(status, run_after, priority DESC, created_at);
CREATE INDEX IF NOT EXISTS idx_jobs_owner         ON jobs(owner_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_jobs_video         ON jobs(video_id);
CREATE INDEX IF NOT EXISTS idx_jobs_stale         ON jobs(status, heartbeat_at);
CREATE INDEX IF NOT EXISTS idx_jobs_owner_running ON jobs(owner_id, status);
