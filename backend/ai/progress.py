"""Phát tiến độ cho Spring Boot đọc (F10 FR-4).

Java đọc stdout theo từng dòng và tìm bốn tiền tố. Mỗi dòng phải là JSON một
dòng, không xuống dòng giữa chừng — nếu không, bộ đọc theo dòng của Java sẽ cắt
đôi object và bỏ qua.

Tiến độ gửi tối đa 1 lần / 2 giây mỗi chặng (FR §6.4): Whisper sinh segment rất
dày, phát hết thì mỗi giây hàng trăm dòng, đầy pipe và Java ghi DB liên tục.
"""

import json
import sys
import time

# Chặng theo FR-5: probe 0-5, tách âm thanh 5-10, Whisper 10-70,
# tinh chỉnh LLM 70-85, phân đoạn 85-100.
STAGE_RANGES = {
    "probe": (0, 5),
    "extract": (5, 10),
    "whisper": (10, 70),
    "refine": (70, 85),
    "segment": (85, 100),
}

_last_emit_at = {}
_last_percent = {}


def _emit(prefix: str, payload: dict) -> None:
    """In một dòng có tiền tố rồi flush ngay.

    flush là bắt buộc: Java đọc theo dòng, nếu để bộ đệm Python giữ lại thì sự
    kiện tiến độ chỉ tới khi tiến trình kết thúc — đúng lỗi mà F10 muốn sửa.
    """
    sys.stdout.write(prefix + json.dumps(payload, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def emit_progress(stage: str, ratio: float, message: str = "") -> None:
    """Phát tiến độ của một chặng.

    Args:
        stage: tên chặng trong STAGE_RANGES.
        ratio: 0.0-1.0 tiến độ trong chặng đó.
        message: mô tả tiếng Việt hiển thị cho người dùng.
    """
    low, high = STAGE_RANGES.get(stage, (0, 100))
    local = max(0.0, min(1.0, float(ratio)))
    percent = int(round(low + (high - low) * local))

    # Không bao giờ lùi: segment của Whisper có thể chồng lấn nên tỉ lệ tính ra
    # đôi khi nhỏ hơn lần trước, và AC-2 cấm percent giảm.
    previous = _last_percent.get(stage, -1)
    if percent < previous:
        percent = previous
    _last_percent[stage] = percent

    now = time.monotonic()
    if now - _last_emit_at.get(stage, 0.0) < 2.0 and percent < 100:
        return
    _last_emit_at[stage] = now

    _emit("@@PROGRESS ", {"stage": stage, "percent": percent, "message": message})


def emit_warn(code: str, message: str) -> None:
    """Cảnh báo không làm hỏng job, gom vào jobs.result.warnings (FR-4b)."""
    _emit("@@WARN ", {"code": code, "message": message})


def emit_usage(feature: str, provider: str, model: str,
               input_tokens: int, output_tokens: int) -> None:
    """Số token đã dùng, cho AiUsageService của F15 (FR-4b)."""
    _emit("@@USAGE ", {
        "feature": feature,
        "provider": provider,
        "model": model,
        "inputTokens": int(input_tokens),
        "outputTokens": int(output_tokens),
    })


def emit_error(code: str, message: str) -> None:
    """Lỗi có mã — Java đánh dấu không thử lại và ghi đúng mã vào jobs.error_code."""
    _emit("@@ERROR ", {"code": code, "message": message})
