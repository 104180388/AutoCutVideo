-- F10 FR-1: máy trạng thái videos.status + cột tiến độ cho SSE.
-- Chạy sau V202612011200__create_jobs.sql vì current_job_id tham chiếu jobs(id).

ALTER TABLE videos ADD COLUMN IF NOT EXISTS progress SMALLINT NOT NULL DEFAULT 0;
ALTER TABLE videos ADD COLUMN IF NOT EXISTS current_job_id UUID REFERENCES jobs(id) ON DELETE SET NULL;

-- Code cũ chỉ ghi 'UPLOADED' nhưng có thể còn giá trị lạ từ dữ liệu thử.
-- Chuẩn hoá trước khi thêm CHECK, nếu không ALTER TABLE sẽ hỏng.
UPDATE videos SET status = 'UPLOADED'
 WHERE status IS NULL
    OR status NOT IN ('UPLOADING','UPLOADED','TRANSCRIBING','TRANSCRIBED',
                      'ANALYZING','READY','REVIEWED','PUBLISHED','FAILED');

-- KHONG them CHECK cho videos.status (spec §6.1 co de). Tren H2, ADD CONSTRAINT
-- len bang videos lam MOI INSERT bao "Check constraint invalid" du status hop le;
-- da thu IN / OR / ANY(ARRAY[...]) deu loi, dung tay thi OK. Kiem o tang Java:
-- VideoEntity + 2 handler chi ghi 9 trang thai cua FR-1. (topics thi them duoc —
-- khac biet nam o FK owner_id cua videos.)

CREATE INDEX IF NOT EXISTS idx_videos_current_job ON videos(current_job_id);

-- F00 AC-6 đòi topic có origin='AI' khi analyze sinh ra, để phân biệt với topic
-- người dùng tự tạo. F10 FR-2 truyền origin vào upsertSegments nên cột phải có
-- trước; nếu không tham số đó không ghi được vào đâu.
ALTER TABLE topics ADD COLUMN IF NOT EXISTS origin VARCHAR(20) NOT NULL DEFAULT 'MANUAL';
ALTER TABLE topics ADD CONSTRAINT chk_topic_origin CHECK (origin IN ('AI','MANUAL'));
