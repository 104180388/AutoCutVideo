-- F02 — Phân quyền & sở hữu dữ liệu
--
-- Ba việc trong một migration:
--   1. Chuẩn hoá users.role về 4 giá trị hệ thống (FR-1), có DEFAULT để INSERT
--      không ghi role vẫn chạy.
--   2. Bảng video_access — bảng quyền DUY NHẤT trên video (AD-1). F35, F36, F49
--      dùng lại bảng này, không tạo bảng thứ hai.
--   3. Đổi ràng buộc hash thành UNIQUE(owner_id, sha256_hash) (FR-9) để hai
--      người upload cùng tệp thì mỗi người có bản riêng.
--
-- Vì sao dùng TIMESTAMP WITH TIME ZONE chứ không TIMESTAMPTZ: H2 (MODE=PostgreSQL)
-- không hiểu TIMESTAMPTZ, sẽ làm FlywayBaselineTest đỏ. Đã chạy thử cả hai.
--
-- Vì sao UNIQUE thường chứ không partial index WHERE sha256_hash IS NOT NULL:
-- H2 không hỗ trợ `CREATE UNIQUE INDEX ... WHERE`, và khi câu đó fail thì tính
-- duy nhất mất luôn mà không ai biết. UNIQUE(owner_id, sha256_hash) chạy được
-- trên cả hai, và Postgres/H2 đều cho nhiều dòng NULL trong unique constraint —
-- đúng thứ ta cần cho upload multipart chưa tính được hash (F11).

-- 1. Chuẩn hoá role. Thứ tự quan trọng: UPDATE trước, đổi DEFAULT, rồi mới thêm
--    CHECK. Thêm CHECK trước khi dọn dữ liệu thì migration fail trên DB có user
--    role tiếng Việt ('Giảng viên').
UPDATE users SET role = UPPER(TRIM(role)) WHERE role IS NOT NULL;
UPDATE users SET role = 'INSTRUCTOR'
 WHERE role IS NULL OR role NOT IN ('ADMIN', 'INSTRUCTOR', 'EDITOR', 'VIEWER');

ALTER TABLE users ALTER COLUMN role SET DEFAULT 'INSTRUCTOR';

ALTER TABLE users DROP CONSTRAINT IF EXISTS chk_user_role;
ALTER TABLE users ADD CONSTRAINT chk_user_role
  CHECK (role IN ('ADMIN', 'INSTRUCTOR', 'EDITOR', 'VIEWER'));

-- 2. Bảng quyền trên video. Khoá chính (video_id, user_id) nghĩa là một người
--    chỉ có một quyền trên một video; đổi quyền là UPDATE, không phải INSERT.
--    granted_by ON DELETE SET NULL để xoá người cấp quyền không kéo theo dòng quyền.
CREATE TABLE IF NOT EXISTS video_access (
    video_id    BIGINT      NOT NULL REFERENCES videos(id) ON DELETE CASCADE,
    user_id     BIGINT      NOT NULL REFERENCES users(id)  ON DELETE CASCADE,
    permission  VARCHAR(10) NOT NULL
                CHECK (permission IN ('OWNER', 'EDITOR', 'REVIEWER', 'VIEWER')),
    granted_by  BIGINT      REFERENCES users(id) ON DELETE SET NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (video_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_video_access_user ON video_access(user_id);

-- Video đã có chủ thì tạo dòng OWNER. Video mồ côi (owner_id IS NULL) do
-- BootstrapAdminRunner gán khi khởi động (FR-8), KHÔNG làm ở đây — Flyway chạy
-- trước runner nên lúc này có thể chưa có Admin nào để gán.
INSERT INTO video_access(video_id, user_id, permission)
SELECT id, owner_id, 'OWNER' FROM videos WHERE owner_id IS NOT NULL
ON CONFLICT DO NOTHING;

-- 3. FR-9: mỗi người một bản video cho cùng một tệp.
--    V1__baseline.sql tạo `CREATE UNIQUE INDEX idx_video_sha256 ON videos(sha256_hash)`
--    — đây là ràng buộc TOÀN CỤC phải bỏ, nếu không thì người thứ hai upload cùng
--    tệp sẽ bị chặn (đúng cái FR-9 muốn cho phép).
--    Trên Neon tên index là `idx_videos_sha256` (có 's') và KHÔNG unique — do
--    ddl-auto dựng bảng trước khi có Flyway. Index đó chỉ để tra theo hash, giữ
--    lại có ích nên không xoá.
DROP INDEX IF EXISTS idx_video_sha256;

-- upload multipart (F11) chỉ có hash sau khi job TRANSCRIBE tính xong, nên cột
-- này phải cho phép NULL. UNIQUE vẫn giữ được vì cả Postgres và H2 đều coi mỗi
-- NULL là khác nhau trong unique constraint.
ALTER TABLE videos ALTER COLUMN sha256_hash DROP NOT NULL;

ALTER TABLE videos DROP CONSTRAINT IF EXISTS uq_videos_owner_sha;
ALTER TABLE videos ADD CONSTRAINT uq_videos_owner_sha UNIQUE (owner_id, sha256_hash);
