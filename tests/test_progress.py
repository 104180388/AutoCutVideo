"""F10 FR-4: định dạng dòng tiến độ mà Spring Boot đọc.

Java đọc stdout theo từng dòng và so khớp tiền tố. Một dòng sai định dạng nghĩa
là sự kiện đó mất — người dùng thấy thanh tiến độ đứng im.
"""

import io
import json
import sys
from contextlib import redirect_stdout
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "backend"))

from ai import progress as p  # noqa: E402


def _capture(fn, *args, **kwargs):
    buf = io.StringIO()
    with redirect_stdout(buf):
        fn(*args, **kwargs)
    return buf.getvalue()


@pytest.fixture(autouse=True)
def _reset_throttle():
    """Mỗi test bắt đầu với bộ đếm sạch, nếu không test sau bị chặn bởi test trước."""
    p._last_emit_at.clear()
    p._last_percent.clear()
    yield
    p._last_emit_at.clear()
    p._last_percent.clear()


def test_emit_progress_format():
    """Đúng tiền tố, đúng JSON, đúng ba khoá mà Java đọc."""
    out = _capture(p.emit_progress, "whisper", 0.45, "Đang bóc băng")

    assert out.startswith("@@PROGRESS "), f"thiếu tiền tố: {out!r}"
    assert out.endswith("\n"), "phải kết thúc bằng xuống dòng, Java đọc theo dòng"

    payload = json.loads(out[len("@@PROGRESS "):].strip())
    assert set(payload) == {"stage", "percent", "message"}
    assert payload["stage"] == "whisper"
    assert payload["message"] == "Đang bóc băng"

    # FR-5: whisper nằm trong 10-70%.
    assert 10 <= payload["percent"] <= 70, payload["percent"]


def test_emit_progress_maps_stage_range():
    """Mỗi chặng ánh xạ đúng dải phần trăm của FR-5."""
    assert json.loads(_capture(p.emit_progress, "probe", 0.0)[len("@@PROGRESS "):])["percent"] == 0
    assert json.loads(_capture(p.emit_progress, "extract", 1.0)[len("@@PROGRESS "):])["percent"] == 10
    assert json.loads(_capture(p.emit_progress, "refine", 1.0)[len("@@PROGRESS "):])["percent"] == 85
    assert json.loads(_capture(p.emit_progress, "segment", 1.0)[len("@@PROGRESS "):])["percent"] == 100


def test_emit_progress_never_decreases():
    """AC-2: percent không bao giờ giảm.

    Whisper trả segment chồng lấn nên tỉ lệ tính ra có lúc nhỏ hơn lần trước.
    Không kẹp thì thanh tiến độ giật lùi và AC-2 trượt.
    """
    first = json.loads(_capture(p.emit_progress, "whisper", 0.6)[len("@@PROGRESS "):])["percent"]
    # Vượt cửa sổ chống dội 2 giây để lần phát thứ hai không bị bỏ.
    p._last_emit_at["whisper"] = 0.0
    second = json.loads(_capture(p.emit_progress, "whisper", 0.2)[len("@@PROGRESS "):])["percent"]

    assert second >= first, f"percent giảm từ {first} xuống {second}"


def test_emit_progress_throttled_to_one_per_two_seconds():
    """Phát tối đa 1 lần/2 giây: Whisper sinh segment rất dày."""
    _capture(p.emit_progress, "whisper", 0.10)
    out = _capture(p.emit_progress, "whisper", 0.11)
    assert out == "", "lần thứ hai trong 2 giây phải bị bỏ"


def test_emit_warn_and_error_formats():
    warn = _capture(p.emit_warn, "DIARIZATION_SKIPPED", "Không tách được người nói")
    assert warn.startswith("@@WARN ")
    payload = json.loads(warn[len("@@WARN "):].strip())
    assert payload["code"] == "DIARIZATION_SKIPPED"

    err = _capture(p.emit_error, "TRANSCRIPT_TOO_LONG", "Transcript quá dài")
    assert err.startswith("@@ERROR ")
    payload = json.loads(err[len("@@ERROR "):].strip())
    assert payload["code"] == "TRANSCRIPT_TOO_LONG"


def test_emit_usage_format():
    """FR-4b: khoá phải camelCase đúng như Java đọc."""
    out = _capture(p.emit_usage, "ANALYZE", "gemini", "gemini-2.0", 1200, 340)
    assert out.startswith("@@USAGE ")
    payload = json.loads(out[len("@@USAGE "):].strip())
    assert payload == {
        "feature": "ANALYZE",
        "provider": "gemini",
        "model": "gemini-2.0",
        "inputTokens": 1200,
        "outputTokens": 340,
    }
