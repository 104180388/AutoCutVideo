-- F02b — Phân hạng người dùng (gói cước)
--
-- Mục tiêu: mỗi người dùng thuộc một gói. Khách CHƯA ĐĂNG NHẬP cũng có gói
-- ('GUEST') để cùng một đoạn code đọc hạn mức, không phải rẽ nhánh if-guest ở
-- từng controller.
--
-- Vì sao gói nằm ở users.plan_code chứ không phải bảng riêng: dự án chưa có khái
-- niệm tổ chức. F49 (đa tổ chức & gói cước) sẽ chuyển gói từ user sang tổ chức và
-- tạo bảng subscriptions. Khi đó migration của F49 chỉ cần đọc plan_code hiện tại
-- để gán gói ban đầu cho tổ chức cá nhân — không mất dữ liệu.
--
-- Vì sao dùng INSERT ... SELECT ... WHERE NOT EXISTS: chạy được trên cả H2 lẫn
-- Postgres, idempotent (chạy lại không sinh dòng trùng), và không phụ thuộc tên
-- ràng buộc. Dạng ON CONFLICT cũng chạy được trên cả hai nhưng khi INSERT nhiều
-- dòng từ VALUES thì phải khớp đúng ràng buộc bị vi phạm — dễ vỡ nếu sau này bảng
-- có thêm unique khác. WHERE NOT EXISTS không có rủi ro đó.

CREATE TABLE IF NOT EXISTS plans (
    code                  VARCHAR(20)  PRIMARY KEY,
    name                  VARCHAR(100) NOT NULL,
    -- Thứ hạng để so sánh "gói này cao hơn gói kia". KHÔNG dùng code để so sánh
    -- chuỗi, vì 'FREE' > 'ENTERPRISE' theo alphabet.
    tier_rank             INT          NOT NULL,
    storage_bytes         BIGINT       NOT NULL,
    ai_minutes_per_month  INT          NOT NULL,
    max_members           INT          NOT NULL DEFAULT 1,
    -- Cờ tính năng. watermark_enabled = phải chèn logo; đây là thứ tính năng
    -- "logo cho người dùng free" cần đọc.
    watermark_enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
    allow_ai_analyze      BOOLEAN      NOT NULL DEFAULT TRUE,
    allow_export          BOOLEAN      NOT NULL DEFAULT TRUE,
    is_active             BOOLEAN      NOT NULL DEFAULT TRUE,
    updated_at            TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 5 gói. GUEST đứng đầu vì khách chưa đăng nhập phải bị chặn sớm nhất, và vì
-- F06 đã có bảng giới hạn riêng cho guest — hai thứ khớp nhau ở tầng khái niệm.
INSERT INTO plans (code, name, tier_rank, storage_bytes, ai_minutes_per_month,
                   max_members, watermark_enabled, allow_ai_analyze, allow_export)
SELECT v.code, v.name, v.tier_rank, v.storage_bytes, v.ai_minutes,
       v.max_members, v.watermark, v.allow_ai, v.allow_export
FROM (VALUES
    ('GUEST',      'Khách chưa đăng nhập', 0,   104857600,     0,   1, TRUE,  TRUE,  FALSE),
    ('FREE',       'Miễn phí',             1,  2147483648,    60,   1, TRUE,  TRUE,  TRUE),
    ('PRO',        'Pro',                  2, 21474836480,   600,   1, FALSE, TRUE,  TRUE),
    ('TEAM',       'Team',                 3, 107374182400, 3000,  20, FALSE, TRUE,  TRUE),
    ('ENTERPRISE', 'Doanh nghiệp',         4, 1099511627776, 20000, 200, FALSE, TRUE, TRUE)
) AS v(code, name, tier_rank, storage_bytes, ai_minutes, max_members, watermark, allow_ai, allow_export)
WHERE NOT EXISTS (SELECT 1 FROM plans p WHERE p.code = v.code);

-- Gói của người dùng. DEFAULT 'FREE' để INSERT không ghi plan_code vẫn chạy —
-- cùng lý do với users.role ở migration rbac.
ALTER TABLE users ADD COLUMN IF NOT EXISTS plan_code VARCHAR(20) NOT NULL DEFAULT 'FREE';

ALTER TABLE users DROP CONSTRAINT IF EXISTS fk_users_plan;
ALTER TABLE users ADD CONSTRAINT fk_users_plan
    FOREIGN KEY (plan_code) REFERENCES plans(code) ON DELETE RESTRICT;

CREATE INDEX IF NOT EXISTS idx_users_plan ON users(plan_code);
