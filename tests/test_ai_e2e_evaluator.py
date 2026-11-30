"""Unit tests (offline, CI-safe) for AUTOCUT_WORK_DIR isolation and AI E2E Autotest Evaluator."""

import importlib
import json
import os
import sys
from pathlib import Path
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


def test_resolve_work_dir_respects_autocut_work_dir_env(tmp_path, monkeypatch):
    """Khi đặt AUTOCUT_WORK_DIR, resolve_work_dir() và AIConfig phải trỏ cache/output/segments vào sandbox."""
    import backend.ai.config_loader as config_mod

    sandbox = tmp_path / "isolated_run"
    monkeypatch.setenv("AUTOCUT_WORK_DIR", str(sandbox))
    monkeypatch.delenv("CACHE_DIR", raising=False)
    monkeypatch.delenv("OUTPUT_DIR", raising=False)
    monkeypatch.delenv("SEGMENTS_DIR", raising=False)

    assert config_mod.resolve_work_dir() == sandbox.resolve()
    cfg = config_mod.AIConfig(config_dict={})
    assert Path(cfg.cache_dir) == sandbox.resolve() / "cache"
    assert Path(cfg.output_dir) == sandbox.resolve() / "output"
    assert Path(cfg.segments_dir) == sandbox.resolve() / "segments"


def test_evaluate_artifacts_passes_for_clean_ai_output():
    """Evaluator phải chấm PASS toàn bộ hard checks cho bộ transcript + segments sạch chuẩn contract."""
    from tests.ai_e2e_autotest import evaluate_artifacts, parse_pipeline_log

    payload = {
        "status": "SUCCESS",
        "mode": "analyzed",
        "transcript": {
            "video": "10mintest.mp4",
            "duration": 600.0,
            "sentences": [
                {"id": "S0001", "start": 0.0, "end": 120.0, "text": "Chào các bạn, hôm nay học về biến và kiểu dữ liệu trong JavaScript."},
                {"id": "S0002", "start": 120.5, "end": 280.0, "text": "Tiếp theo chúng ta tìm hiểu toán tử và câu lệnh điều kiện if else."},
                {"id": "S0003", "start": 281.0, "end": 450.0, "text": "Bây giờ sang phần vòng lặp for và while kèm ví dụ thực hành."},
                {"id": "S0004", "start": 451.0, "end": 598.0, "text": "Tổng kết lại toàn bộ kiến thức chính của buổi học hôm nay."},
            ],
        },
        "segmentsData": {
            "video": "10mintest.mp4",
            "lesson": "10mintest",
            "mode": "analyzed",
            "reviewed": False,
            "segments": [
                {
                    "id": "seg_ai_01",
                    "section_no": 1,
                    "section": "01_ly-thuyet",
                    "topic_no": 1,
                    "topic": "Biến & Kiểu dữ liệu",
                    "slug": "bien-va-kieu-du-lieu",
                    "start_id": "S0001",
                    "end_id": "S0002",
                    "start": 0.0,
                    "end": 280.5,
                    "parts": [{"part": 1, "start": 0.0, "end": 280.5, "file": "01_bien-va-kieu-du-lieu.mp4"}],
                },
                {
                    "id": "seg_ai_02",
                    "section_no": 2,
                    "section": "02_thuc-hanh-vi-du",
                    "topic_no": 2,
                    "topic": "Vòng lặp & Tổng kết",
                    "slug": "vong-lap-va-tong-ket",
                    "start_id": "S0003",
                    "end_id": "S0004",
                    "start": 280.5,
                    "end": 600.0,
                    "parts": [{"part": 1, "start": 280.5, "end": 600.0, "file": "02_vong-lap-va-tong-ket.mp4"}],
                },
            ],
        },
    }
    sample_log = (
        "2026-11-29 - AutoCut.AI.Groq - INFO - [GROQ] Model: whisper-large-v3\n"
        "2026-11-29 - AutoCut.AI.Refiner - INFO - [GROQ] Model: openai/gpt-oss-20b\n"
        "2026-11-29 - AutoCut.AI.Refiner - INFO - [GROQ] Model: openai/gpt-oss-120b\n"
        "2026-11-29 - AutoCut.AI.CLI - INFO - [CLI] Metrics: total=42.50s (stt_refine=30.10s, segment=12.40s) "
        "| model=openai/gpt-oss-120b | calls=7 | tokens=9800 (in=7200, out=2600)\n"
    )
    log_stats = parse_pipeline_log(sample_log)
    assert log_stats["metrics"]["total_sec"] == pytest.approx(42.5)
    assert log_stats["metrics"]["total_tokens"] == 9800
    assert log_stats["metrics"]["prompt_tokens"] == 7200
    assert log_stats["metrics"]["completion_tokens"] == 2600

    report = evaluate_artifacts(
        payload=payload,
        expected_duration=602.45,
        exit_code=0,
        log_stats=log_stats,
        enforce_max_duration=False,
        max_duration=0.0,
    )
    assert report["passed"] is True, f"Kỳ vọng PASS, lỗi: {[c for c in report['hard_checks'] if not c['passed']]}"
    assert report["summary"]["sentence_count"] == 4
    assert report["summary"]["segment_count"] == 2


def test_evaluate_artifacts_detects_hallucination_gap_dangling_and_dummy_fallback():
    """Evaluator phải bắt chính xác các lỗi: rác CJK, khe hở segments, câu nối bỏ lửng, và tên phân đoạn dummy."""
    from tests.ai_e2e_autotest import evaluate_artifacts

    bad_payload = {
        "status": "SUCCESS",
        "mode": "analyzed",
        "transcript": {
            "video": "10mintest.mp4",
            "duration": 600.0,
            "sentences": [
                {"id": "S0001", "start": 0.0, "end": 100.0, "text": "Xin chào 습니다 kênh kênh kênh kênh."},
                {"id": "S0002", "start": 100.0, "end": 102.0, "text": "Thì."},
                {"id": "S0003", "start": 102.0, "end": 600.0, "text": "Nội dung kết thúc bài học."},
            ],
        },
        "segmentsData": {
            "video": "10mintest.mp4",
            "lesson": "10mintest",
            "mode": "analyzed",
            "reviewed": False,
            "segments": [
                {
                    "id": "seg_ai_01",
                    "section_no": 1,
                    "section": "01_Doan1",
                    "topic_no": 1,
                    "topic": "Phân đoạn 1",
                    "slug": "phan doan sai!",
                    "start_id": "S0001",
                    "end_id": "S0002",  # kết thúc bằng câu nối lửng "Thì."
                    "start": 0.0,
                    "end": 102.0,
                    "parts": [{"part": 1, "start": 0.0, "end": 102.0, "file": "01.mp4"}],
                },
                {
                    "id": "seg_ai_02",
                    "section_no": 2,
                    "section": "02_Doan2",
                    "topic_no": 2,
                    "topic": "Phân đoạn 2",
                    "slug": "doan-2",
                    "start_id": "S0003",
                    "end_id": "S9999",  # ID không tồn tại
                    "start": 110.0,     # khe hở 8s so với 102.0
                    "end": 600.0,
                    "parts": [{"part": 1, "start": 110.0, "end": 600.0, "file": "02.mp4"}],
                },
            ],
        },
    }

    report = evaluate_artifacts(
        payload=bad_payload,
        expected_duration=600.0,
        exit_code=0,
        log_stats={},
        enforce_max_duration=False,
        max_duration=0.0,
    )
    assert report["passed"] is False
    failed_names = {c["name"] for c in report["hard_checks"] if not c["passed"]}
    assert "transcript_no_hallucination_artifacts" in failed_names
    assert "segments_non_empty_and_not_dummy" in failed_names
    assert "segments_contiguous_and_full_span" in failed_names
    assert "segments_valid_sentence_ids_and_slugs" in failed_names
    assert "segments_no_micro_clips_or_dangling_end" in failed_names


def test_compare_with_previous_report_computes_deltas_and_markdown(tmp_path):
    """So sánh báo cáo mới với lần chạy liền trước cùng video & mode, sinh markdown tóm tắt rõ ràng."""
    from tests.ai_e2e_autotest import compare_with_previous_report, render_markdown_report

    prev_dir = tmp_path / "20261129_100000_10mintest_cli"
    prev_dir.mkdir()
    prev_report = {
        "run_id": "20261129_100000_10mintest_cli",
        "video": "10mintest.mp4",
        "mode": "cli",
        "passed": True,
        "summary": {
            "elapsed_sec": 50.0,
            "sentence_count": 120,
            "segment_count": 5,
            "total_tokens": 11000,
            "hard_checks_passed": 10,
            "hard_checks_total": 10,
        },
    }
    (prev_dir / "report.json").write_text(json.dumps(prev_report), encoding="utf-8")

    curr_report = {
        "run_id": "20261129_110000_10mintest_cli",
        "video": "10mintest.mp4",
        "mode": "cli",
        "passed": True,
        "hard_checks": [{"name": "pipeline_exit_and_contract", "passed": True, "detail": "OK"}],
        "warnings": [],
        "summary": {
            "elapsed_sec": 38.5,
            "sentence_count": 128,
            "segment_count": 6,
            "total_tokens": 9500,
            "hard_checks_passed": 10,
            "hard_checks_total": 10,
            "expected_duration_sec": 602.45,
            "transcript_duration_sec": 602.0,
            "duration_coverage_pct": 99.1,
            "segment_min_sec": 65.0,
            "segment_avg_sec": 100.3,
            "segment_max_sec": 150.0,
            "models_used": ["openai/gpt-oss-20b", "openai/gpt-oss-120b"],
        },
        "segments_preview": [
            {"no": 1, "section": "01_gioi-thieu", "topic": "Mở đầu", "start": 0.0, "end": 65.0, "duration": 65.0}
        ],
    }

    diff = compare_with_previous_report(tmp_path, curr_report)
    assert diff is not None
    assert diff["previous_run_id"] == "20261129_100000_10mintest_cli"
    assert diff["delta_elapsed_sec"] == pytest.approx(-11.5)
    assert diff["delta_sentence_count"] == 8
    assert diff["delta_segment_count"] == 1
    assert diff["delta_total_tokens"] == -1500

    md = render_markdown_report(curr_report, diff)
    assert "10mintest.mp4" in md
    assert "PASS" in md
    assert "-11.5" in md
    assert "Mở đầu" in md


def test_file_snapshot_guard_restores_existing_and_removes_new_files(tmp_path):
    """Snapshot guard của chế độ --with-backend phải khôi phục file gốc và xóa file mới phát sinh."""
    from tests.ai_e2e_autotest import FileSnapshotGuard

    existing = tmp_path / "existing.json"
    existing.write_text('{"old": true}', encoding="utf-8")
    newly_created = tmp_path / "created_during_run.json"

    with FileSnapshotGuard([existing, newly_created]):
        existing.write_text('{"overwritten": true}', encoding="utf-8")
        newly_created.write_text('{"temp": true}', encoding="utf-8")

    assert existing.read_text(encoding="utf-8") == '{"old": true}'
    assert not newly_created.exists()
