-- F09 — Hàng đợi job bền vững, lưu trong Postgres/H2 thay cho ConcurrentHashMap trong RAM.
-- Chạy được cả Postgres (Neon) lẫn H2 MODE=PostgreSQL dùng trong test.
--
-- Khác biệt cần nhớ: H2 không có kiểu JSONB. Dùng TEXT và để Jackson tự
-- serialize/deserialize, nhờ vậy cùng một entity chạy được ở cả hai nơi.

CREATE TABLE IF NOT EXISTS jobs (
    id               UUID PRIMARY KEY,
    type             VARCHAR(30)  NOT NULL,
    status           VARCHAR(20)  NOT NULL DEFAULT 'QUEUED',
    owner_id         BIGINT REFERENCES users(id) ON DELETE SET NULL,
    video_id         BIGINT REFERENCES videos(id) ON DELETE CASCADE,
    priority         SMALLINT     NOT NULL DEFAULT 0,
    payload          TEXT         NOT NULL,
    result           TEXT,
    progress         SMALLINT     NOT NULL DEFAULT 0,
    message          VARCHAR(500),
    error_code       VARCHAR(50),
    error_message    TEXT,
    attempts         SMALLINT     NOT NULL DEFAULT 0,
    max_attempts     SMALLINT     NOT NULL DEFAULT 3,
    cancel_requested BOOLEAN      NOT NULL DEFAULT FALSE,
    run_after        TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    locked_by        VARCHAR(100),
    locked_at        TIMESTAMP WITH TIME ZONE,
    heartbeat_at     TIMESTAMP WITH TIME ZONE,
    started_at       TIMESTAMP WITH TIME ZONE,
    finished_at      TIMESTAMP WITH TIME ZONE,
    created_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Truy vấn lấy job luôn lọc theo (status, run_after) rồi sắp theo priority.
CREATE INDEX IF NOT EXISTS idx_jobs_pick ON jobs(status, run_after, priority, created_at);
CREATE INDEX IF NOT EXISTS idx_jobs_owner ON jobs(owner_id, created_at);
CREATE INDEX IF NOT EXISTS idx_jobs_video ON jobs(video_id);
CREATE INDEX IF NOT EXISTS idx_jobs_stale ON jobs(heartbeat_at);
CREATE INDEX IF NOT EXISTS idx_jobs_owner_running ON jobs(owner_id, status);
