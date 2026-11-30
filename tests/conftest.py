"""Pytest fixtures dùng chung cho bộ kiểm thử AI."""

from pathlib import Path
import pytest


@pytest.fixture(autouse=True)
def _isolate_gemini_model_health_file(monkeypatch, tmp_path: Path):
    """Cách ly cache/gemini_model_health.json khỏi đĩa thật để các test không làm nhiễu nhau."""
    import backend.ai.transcript_refiner as refiner_mod

    monkeypatch.setattr(
        refiner_mod,
        "MODEL_HEALTH_FILE",
        tmp_path / "gemini_model_health.json",
        raising=False,
    )
