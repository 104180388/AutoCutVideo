"""AutoCut AI Pipeline E2E Autotest Harness (SV2).

Chạy kiểm thử toàn trình hệ thống AI trên video thật trong `tests/video/` với cơ chế
cô lập hoàn toàn kết quả vào `tests/reports/<run_id>/` (không làm bẩn `transcripts/`,
`segments/`, `cache/` trên Git và không upload rác lên R2/Postgres).

Cách dùng:
  1. Mặc định (chạy thẳng Python AI CLI trong sandbox cô lập, bỏ qua cache):
       python tests/ai_e2e_autotest.py
       python tests/ai_e2e_autotest.py --video 10mintest.mp4

  2. Kiểm thử tích hợp với Java Spring Boot Backend (/api/video/analyze):
       python tests/ai_e2e_autotest.py --with-backend
       python tests/ai_e2e_autotest.py --with-backend --backend-url http://localhost:8080
"""

from __future__ import annotations

import argparse
from datetime import datetime
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from typing import Any, Dict, List, Optional, Sequence
import urllib.error
import urllib.request

REPO_ROOT = Path(__file__).resolve().parent.parent
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from backend.ai.cli import MEDIA_EXTENSIONS, is_valid_real_transcript
from backend.ai.config_loader import atomic_write_text, load_yaml_config
from backend.ai.groq_service import get_video_duration_seconds
from backend.ai.post_processor import sanitize_transcript_stem
from backend.ai.transcript_refiner import _is_dangling_connector
from backend.ai.whisper_service import compute_file_sha256

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

VIDEOS_DIR = REPO_ROOT / "tests" / "video"
DEFAULT_REPORTS_DIR = REPO_ROOT / "tests" / "reports"

_CJK_RE = re.compile(r"[\uac00-\ud7a3\u4e00-\u9fff\u3040-\u30ff]")
_REPEAT_LOOP_RE = re.compile(r"\b(\w+)(?:\s+\1){3,}\b", re.IGNORECASE)
_SLUG_RE = re.compile(r"^[a-z0-9]+(?:-[a-z0-9]+)*$")
_DUMMY_TOPIC_RE = re.compile(r"^(?:phân đoạn|phan doan|nội dung phần|noi dung phan)\s+\d+$", re.IGNORECASE)
_METRICS_RE = re.compile(
    r"\[CLI\]\s+Metrics:\s+total=([\d.]+)s\s+\(stt_refine=([\d.]+)s,\s*segment=([\d.]+)s\)"
    r"\s*\|\s*model=([^|]+?)\s*\|\s*calls=(\d+)\s*\|\s*tokens=(\d+)\s+\(in=(\d+),\s*out=(\d+)\)"
)
_MODEL_LOG_RE = re.compile(r"\[(GROQ|GEMINI|SEGMENT_LLM)\]\s+Model:\s+([^\s]+)")


class FileSnapshotGuard:
    """Sao lưu các tệp trước khi chạy `--with-backend` và khôi phục nguyên trạng trong `finally`."""

    def __init__(self, paths: Sequence[Path]):
        self.paths: List[Path] = [Path(p) for p in paths]
        self._backups: Dict[Path, Optional[bytes]] = {}

    def __enter__(self) -> "FileSnapshotGuard":
        for p in self.paths:
            if p.exists() and p.is_file():
                self._backups[p] = p.read_bytes()
            else:
                self._backups[p] = None
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        for p, data in self._backups.items():
            try:
                if data is None:
                    if p.exists():
                        p.unlink()
                else:
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_bytes(data)
            except OSError:
                pass


def link_or_copy_video(src: Path, dst: Path) -> None:
    """Tạo hardlink (0 byte, tức thì) nếu cùng ổ đĩa; fallback sang copy nếu khác phân vùng."""
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.exists():
        dst.unlink()
    try:
        os.link(src, dst)
    except OSError:
        shutil.copy2(src, dst)


def parse_pipeline_log(log_text: str) -> Dict[str, Any]:
    """Trích thống kê model, token, latency và số lần fallback từ log thực thi AI."""
    models_seen: List[str] = []
    for match in _MODEL_LOG_RE.finditer(log_text or ""):
        model_id = match.group(2).strip()
        if model_id and model_id not in models_seen:
            models_seen.append(model_id)

    metrics: Dict[str, Any] = {}
    metrics_matches = list(_METRICS_RE.finditer(log_text or ""))
    if metrics_matches:
        m = metrics_matches[-1]
        metrics = {
            "total_sec": float(m.group(1)),
            "stt_refine_sec": float(m.group(2)),
            "segment_sec": float(m.group(3)),
            "model": m.group(4).strip(),
            "calls": int(m.group(5)),
            "total_tokens": int(m.group(6)),
            "prompt_tokens": int(m.group(7)),
            "completion_tokens": int(m.group(8)),
        }

    return {
        "models_seen": models_seen,
        "metrics": metrics,
        "fallback_whisper_local": "Groq fallback -> Whisper cuc bo" in (log_text or ""),
        "fallback_refiner_local": "Refiner fallback -> tach cau cuc bo" in (log_text or ""),
        "quota_429_hits": len(re.findall(r"TOKEN_OR_QUOTA_EXHAUSTED|429", log_text or "")),
        "overload_503_hits": len(re.findall(r"503|UNAVAILABLE", log_text or "")),
    }


def _make_check(name: str, passed: bool, detail: str) -> Dict[str, Any]:
    return {"name": name, "passed": bool(passed), "detail": detail}


def evaluate_artifacts(
    payload: Optional[Dict[str, Any]],
    expected_duration: float,
    exit_code: int,
    log_stats: Optional[Dict[str, Any]] = None,
    enforce_max_duration: bool = False,
    max_duration: float = 0.0,
) -> Dict[str, Any]:
    """Đánh giá tự động thành phẩm transcript + segments theo 2 tầng (Hard Checks & Quality Metrics)."""
    checks: List[Dict[str, Any]] = []
    warnings: List[str] = []
    log_stats = log_stats or {}

    # 1. Pipeline exit & Data Contract
    is_valid_contract = (
        exit_code == 0
        and isinstance(payload, dict)
        and payload.get("status") == "SUCCESS"
        and payload.get("mode") == "analyzed"
        and isinstance(payload.get("transcript"), dict)
        and isinstance(payload.get("segmentsData"), dict)
    )
    checks.append(
        _make_check(
            "pipeline_exit_and_contract",
            is_valid_contract,
            f"exit={exit_code}, status={payload.get('status') if isinstance(payload, dict) else None}, "
            f"mode={payload.get('mode') if isinstance(payload, dict) else None}",
        )
    )

    transcript = (payload or {}).get("transcript") or {}
    segments_data = (payload or {}).get("segmentsData") or {}
    sentences: List[Dict[str, Any]] = transcript.get("sentences") or []
    segments: List[Dict[str, Any]] = segments_data.get("segments") or []

    # 2. Transcript thật, không rỗng, không placeholder giả
    real_transcript_ok = len(sentences) >= 2 and is_valid_real_transcript(transcript, expected_duration=expected_duration)
    checks.append(
        _make_check(
            "transcript_real_and_non_empty",
            real_transcript_ok,
            f"{len(sentences)} câu thoại",
        )
    )

    # 3. Mã câu S0001..Sxxxx liên tục & timestamp đơn điệu tăng dần
    id_order_errors: List[str] = []
    ts_errors: List[str] = []
    digit_count = 5 if len(sentences) > 9999 else 4
    prev_start = -1.0
    prev_end = 0.0
    for idx, s in enumerate(sentences, start=1):
        expected_id = f"S{idx:0{digit_count}d}"
        sid = str(s.get("id") or "")
        if sid != expected_id:
            id_order_errors.append(f"#{idx}: {sid}!={expected_id}")
        s_start = float(s.get("start") or 0.0)
        s_end = float(s.get("end") or 0.0)
        if s_start < 0 or s_end <= s_start:
            ts_errors.append(f"{sid}[{s_start}->{s_end}]")
        elif idx > 1 and (s_start < prev_start - 0.01 or s_start < prev_end - 0.15):
            ts_errors.append(f"{sid} overlap/rewind ({s_start}<{prev_end})")
        prev_start = s_start
        prev_end = s_end

    checks.append(
        _make_check(
            "transcript_ids_and_timestamps_monotonic",
            len(sentences) > 0 and not id_order_errors and not ts_errors,
            "OK" if (sentences and not id_order_errors and not ts_errors)
            else f"id_err={id_order_errors[:3]}, ts_err={ts_errors[:3]}",
        )
    )

    # 4. Độ phủ thời lượng transcript so với video gốc
    trans_dur = float(transcript.get("duration") or 0.0)
    ref_dur = expected_duration if expected_duration > 0 else trans_dur
    last_sent_end = float(sentences[-1].get("end") or 0.0) if sentences else 0.0
    coverage_pct = round((last_sent_end / ref_dur) * 100.0, 1) if ref_dur > 0 else 0.0
    dur_diff_pct = abs(trans_dur - ref_dur) / ref_dur * 100.0 if ref_dur > 0 and trans_dur > 0 else 0.0
    dur_ok = trans_dur > 0 and dur_diff_pct <= 12.0 and coverage_pct >= 40.0
    if dur_ok and coverage_pct < 75.0:
        warnings.append(f"Độ phủ lời thoại thấp ({coverage_pct:.1f}% thời lượng video — kiểm tra đoạn nhạc/im lặng cuối).")
    checks.append(
        _make_check(
            "transcript_duration_coverage",
            dur_ok,
            f"video={ref_dur:.1f}s, transcript={trans_dur:.1f}s, last_sentence={last_sent_end:.1f}s ({coverage_pct:.1f}%)",
        )
    )

    # 5. Không còn rác ảo giác CJK hoặc lặp từ vô tận
    hallucination_hits: List[str] = []
    for s in sentences:
        txt = str(s.get("text") or "")
        if _CJK_RE.search(txt) or _REPEAT_LOOP_RE.search(txt):
            hallucination_hits.append(f"{s.get('id')}: {txt[:40]}")
    checks.append(
        _make_check(
            "transcript_no_hallucination_artifacts",
            len(hallucination_hits) == 0,
            "OK" if not hallucination_hits else f"Phát hiện {len(hallucination_hits)} câu rác: {hallucination_hits[:3]}",
        )
    )

    # 6. Segments không rỗng và không phải phân đoạn dummy chia đều
    dummy_hits = [str(seg.get("topic") or "") for seg in segments if _DUMMY_TOPIC_RE.match(str(seg.get("topic") or "").strip())]
    segs_real_ok = len(segments) >= 1 and len(dummy_hits) == 0
    if ref_dur >= 300.0 and len(segments) < 2:
        warnings.append(f"Video dài {ref_dur:.0f}s nhưng chỉ chia thành {len(segments)} phân đoạn.")
    checks.append(
        _make_check(
            "segments_non_empty_and_not_dummy",
            segs_real_ok,
            f"{len(segments)} phân đoạn" + (f" (dummy: {dummy_hits[:3]})" if dummy_hits else ""),
        )
    )

    # 7. Segments nối tiếp liên tục (zero-gap) phủ trọn 0 -> duration + đồng bộ parts[]
    cont_errors: List[str] = []
    target_end_dur = trans_dur if trans_dur > 0 else ref_dur
    if segments:
        first_start = float(segments[0].get("start") or 0.0)
        last_end = float(segments[-1].get("end") or 0.0)
        if abs(first_start) > 0.5:
            cont_errors.append(f"seg#1 start={first_start}s!=0")
        if target_end_dur > 0 and abs(last_end - target_end_dur) > 1.5:
            cont_errors.append(f"last end={last_end}s!=dur({target_end_dur:.1f}s)")
        for i, seg in enumerate(segments):
            st = float(seg.get("start") or 0.0)
            en = float(seg.get("end") or 0.0)
            if en <= st:
                cont_errors.append(f"seg#{i + 1} invalid [{st}->{en}]")
            if i > 0:
                prev_seg_end = float(segments[i - 1].get("end") or 0.0)
                if abs(st - prev_seg_end) > 0.5:
                    cont_errors.append(f"gap/overlap giữa seg#{i} ({prev_seg_end}s) và seg#{i + 1} ({st}s)")
            parts = seg.get("parts") or []
            if not parts:
                cont_errors.append(f"seg#{i + 1} thiếu parts[]")
            else:
                if abs(float(parts[0].get("start") or 0.0) - st) > 0.5 or abs(float(parts[-1].get("end") or 0.0) - en) > 0.5:
                    cont_errors.append(f"seg#{i + 1} parts[] lệch biên")
    else:
        cont_errors.append("Danh sách segments rỗng")
    checks.append(
        _make_check(
            "segments_contiguous_and_full_span",
            len(cont_errors) == 0,
            "OK" if not cont_errors else "; ".join(cont_errors[:4]),
        )
    )

    # 8. Mọi start_id/end_id tồn tại trong transcript & slug ASCII hợp lệ
    sent_idx_map = {str(s.get("id") or ""): i for i, s in enumerate(sentences)}
    sent_text_map = {str(s.get("id") or ""): str(s.get("text") or "") for s in sentences}
    id_slug_errors: List[str] = []
    for i, seg in enumerate(segments, start=1):
        sid = str(seg.get("start_id") or "")
        eid = str(seg.get("end_id") or "")
        slug = str(seg.get("slug") or "")
        if sid not in sent_idx_map or eid not in sent_idx_map:
            id_slug_errors.append(f"seg#{i} ID không tồn tại ({sid}->{eid})")
        elif sent_idx_map[sid] > sent_idx_map[eid]:
            id_slug_errors.append(f"seg#{i} start_id > end_id ({sid}->{eid})")
        if not slug or not _SLUG_RE.match(slug):
            id_slug_errors.append(f"seg#{i} slug không hợp lệ ({slug!r})")
    checks.append(
        _make_check(
            "segments_valid_sentence_ids_and_slugs",
            len(segments) > 0 and len(id_slug_errors) == 0,
            "OK" if (segments and not id_slug_errors) else "; ".join(id_slug_errors[:4]),
        )
    )

    # 9. Không có phân đoạn vụn < 5s (video > 15s) và không kết thúc bằng câu nối bỏ lửng
    boundary_errors: List[str] = []
    for i, seg in enumerate(segments):
        seg_dur = float(seg.get("end") or 0.0) - float(seg.get("start") or 0.0)
        if ref_dur > 15.0 and seg_dur < 5.0:
            boundary_errors.append(f"seg#{i + 1} quá ngắn ({seg_dur:.1f}s)")
        if i < len(segments) - 1:
            eid = str(seg.get("end_id") or "")
            end_text = sent_text_map.get(eid, "")
            if end_text and _is_dangling_connector(end_text):
                boundary_errors.append(f"seg#{i + 1} kết thúc bằng câu nối lửng {eid}='{end_text}'")
    checks.append(
        _make_check(
            "segments_no_micro_clips_or_dangling_end",
            len(segments) > 0 and len(boundary_errors) == 0,
            "OK" if (segments and not boundary_errors) else "; ".join(boundary_errors[:4]),
        )
    )

    # 10. Tuân thủ chính sách thời lượng tối đa theo config.yaml
    policy_errors: List[str] = []
    if enforce_max_duration and max_duration > 0:
        for i, seg in enumerate(segments, start=1):
            seg_dur = float(seg.get("end") or 0.0) - float(seg.get("start") or 0.0)
            if seg_dur > max_duration + 1.0:
                policy_errors.append(f"seg#{i} dài {seg_dur:.1f}s > {max_duration:.1f}s")
    checks.append(
        _make_check(
            "segments_duration_policy_compliant",
            len(policy_errors) == 0,
            "OK (theo nội dung, không cưỡng chế trần)" if not (enforce_max_duration and max_duration > 0)
            else ("OK" if not policy_errors else "; ".join(policy_errors[:3])),
        )
    )

    if log_stats.get("fallback_whisper_local"):
        warnings.append("STT đã fallback sang Faster-Whisper cục bộ (Groq Whisper gặp sự cố).")
    if log_stats.get("fallback_refiner_local"):
        warnings.append("Refiner đã fallback sang tách câu cục bộ (không hiệu đính bằng LLM).")
    if int(log_stats.get("quota_429_hits") or 0) > 0:
        warnings.append(f"Gặp {log_stats['quota_429_hits']} lượt cảnh báo quota/429 trong phiên.")

    seg_durations = [round(float(seg.get("end") or 0.0) - float(seg.get("start") or 0.0), 2) for seg in segments]
    total_words = sum(len(str(s.get("text") or "").split()) for s in sentences)
    metrics_info = log_stats.get("metrics") or {}
    models_used = list(log_stats.get("models_seen") or [])
    if metrics_info.get("model"):
        for m in str(metrics_info["model"]).split(","):
            m_clean = m.strip()
            if m_clean and m_clean != "none" and m_clean not in models_used:
                models_used.append(m_clean)

    passed_count = sum(1 for c in checks if c["passed"])
    summary = {
        "hard_checks_passed": passed_count,
        "hard_checks_total": len(checks),
        "expected_duration_sec": round(ref_dur, 2),
        "transcript_duration_sec": round(trans_dur, 2),
        "duration_coverage_pct": coverage_pct,
        "sentence_count": len(sentences),
        "total_words": total_words,
        "avg_words_per_sentence": round(total_words / len(sentences), 1) if sentences else 0.0,
        "segment_count": len(segments),
        "section_count": len({str(seg.get("section") or "") for seg in segments}),
        "segment_min_sec": min(seg_durations) if seg_durations else 0.0,
        "segment_avg_sec": round(sum(seg_durations) / len(seg_durations), 1) if seg_durations else 0.0,
        "segment_max_sec": max(seg_durations) if seg_durations else 0.0,
        "elapsed_sec": round(float(metrics_info.get("total_sec") or 0.0), 2),
        "stt_refine_sec": round(float(metrics_info.get("stt_refine_sec") or 0.0), 2),
        "segment_sec": round(float(metrics_info.get("segment_sec") or 0.0), 2),
        "llm_calls": int(metrics_info.get("calls") or 0),
        "prompt_tokens": int(metrics_info.get("prompt_tokens") or 0),
        "completion_tokens": int(metrics_info.get("completion_tokens") or 0),
        "total_tokens": int(metrics_info.get("total_tokens") or 0),
        "models_used": models_used,
    }

    segments_preview = [
        {
            "no": idx,
            "section": str(seg.get("section") or ""),
            "topic": str(seg.get("topic") or ""),
            "slug": str(seg.get("slug") or ""),
            "start_id": str(seg.get("start_id") or ""),
            "end_id": str(seg.get("end_id") or ""),
            "start": float(seg.get("start") or 0.0),
            "end": float(seg.get("end") or 0.0),
            "duration": round(float(seg.get("end") or 0.0) - float(seg.get("start") or 0.0), 1),
        }
        for idx, seg in enumerate(segments, start=1)
    ]

    return {
        "passed": passed_count == len(checks),
        "hard_checks": checks,
        "warnings": warnings,
        "summary": summary,
        "segments_preview": segments_preview,
    }


def compare_with_previous_report(reports_dir: Path, current_report: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """Tìm report.json gần nhất trước đó của cùng video + mode để tính chênh lệch (regression diff)."""
    if not reports_dir.exists():
        return None
    curr_run_id = current_report.get("run_id")
    curr_video = current_report.get("video")
    curr_mode = current_report.get("mode")

    candidates: List[tuple[str, Dict[str, Any]]] = []
    for sub in sorted(reports_dir.iterdir(), reverse=True):
        if not sub.is_dir() or sub.name == curr_run_id:
            continue
        rep_file = sub / "report.json"
        if not rep_file.exists():
            continue
        try:
            data = json.loads(rep_file.read_text(encoding="utf-8"))
        except Exception:
            continue
        if data.get("video") == curr_video and data.get("mode") == curr_mode:
            candidates.append((sub.name, data))
            break

    if not candidates:
        return None

    prev_id, prev = candidates[0]
    p_sum = prev.get("summary") or {}
    c_sum = current_report.get("summary") or {}
    return {
        "previous_run_id": prev.get("run_id") or prev_id,
        "previous_passed": bool(prev.get("passed")),
        "delta_elapsed_sec": round(float(c_sum.get("elapsed_sec") or 0.0) - float(p_sum.get("elapsed_sec") or 0.0), 2),
        "delta_sentence_count": int(c_sum.get("sentence_count") or 0) - int(p_sum.get("sentence_count") or 0),
        "delta_segment_count": int(c_sum.get("segment_count") or 0) - int(p_sum.get("segment_count") or 0),
        "delta_total_tokens": int(c_sum.get("total_tokens") or 0) - int(p_sum.get("total_tokens") or 0),
        "delta_hard_checks_passed": int(c_sum.get("hard_checks_passed") or 0) - int(p_sum.get("hard_checks_passed") or 0),
    }


def _fmt_delta(val: float | int, suffix: str = "") -> str:
    sign = "+" if val > 0 else ""
    return f"{sign}{val}{suffix}"


def render_markdown_report(report: Dict[str, Any], diff: Optional[Dict[str, Any]] = None) -> str:
    """Sinh báo cáo Markdown trực quan cho 1 lượt chạy E2E AI."""
    status_badge = "PASS" if report.get("passed") else "FAIL"
    s = report.get("summary") or {}
    lines: List[str] = [
        f"# AI E2E Autotest Report — `{report.get('video')}` [{status_badge}]",
        "",
        f"- **Run ID**: `{report.get('run_id')}`",
        f"- **Chế độ**: `{report.get('mode')}`",
        f"- **Hard Checks**: **{s.get('hard_checks_passed', 0)}/{s.get('hard_checks_total', 0)}**",
        f"- **Thời gian chạy**: `{s.get('elapsed_sec', 0.0)}s` (STT+Refine: `{s.get('stt_refine_sec', 0.0)}s`, Segment: `{s.get('segment_sec', 0.0)}s`)",
        f"- **Model thực dùng**: `{', '.join(s.get('models_used') or []) or 'N/A'}`",
        f"- **Tokens LLM**: `{s.get('total_tokens', 0)}` (in=`{s.get('prompt_tokens', 0)}`, out=`{s.get('completion_tokens', 0)}`, calls=`{s.get('llm_calls', 0)}`)",
        f"- **Transcript**: `{s.get('sentence_count', 0)}` câu, `{s.get('total_words', 0)}` từ, phủ `{s.get('duration_coverage_pct', 0.0)}%` (`{s.get('transcript_duration_sec', 0.0)}s` / `{s.get('expected_duration_sec', 0.0)}s`)",
        f"- **Segments**: `{s.get('segment_count', 0)}` phân đoạn (min=`{s.get('segment_min_sec', 0.0)}s`, avg=`{s.get('segment_avg_sec', 0.0)}s`, max=`{s.get('segment_max_sec', 0.0)}s`)",
        "",
    ]

    if diff:
        lines.extend([
            f"## So sánh với lần chạy trước (`{diff['previous_run_id']}`)",
            "",
            "| Chỉ số | Thay đổi |",
            "| :--- | :--- |",
            f"| Thời gian chạy | `{_fmt_delta(diff['delta_elapsed_sec'], 's')}` |",
            f"| Số câu transcript | `{_fmt_delta(diff['delta_sentence_count'])}` |",
            f"| Số phân đoạn | `{_fmt_delta(diff['delta_segment_count'])}` |",
            f"| Tổng tokens LLM | `{_fmt_delta(diff['delta_total_tokens'])}` |",
            f"| Hard checks pass | `{_fmt_delta(diff['delta_hard_checks_passed'])}` |",
            "",
        ])

    if report.get("warnings"):
        lines.append("## Cảnh báo chất lượng")
        lines.append("")
        for w in report["warnings"]:
            lines.append(f"- {w}")
        lines.append("")

    lines.extend([
        "## Hard Checks",
        "",
        "| Trạng thái | Kiểm tra | Chi tiết |",
        "| :---: | :--- | :--- |",
    ])
    for chk in report.get("hard_checks") or []:
        icon = "PASS" if chk["passed"] else "FAIL"
        lines.append(f"| {icon} | `{chk['name']}` | {chk['detail']} |")
    lines.append("")

    segs = report.get("segments_preview") or []
    if segs:
        lines.extend([
            "## Danh sách phân đoạn thành phẩm",
            "",
            "| # | Section | Chủ đề (Topic) | Mốc thời gian | Thời lượng |",
            "| :-: | :--- | :--- | :--- | ---: |",
        ])
        for seg in segs:
            lines.append(
                f"| {seg['no']} | `{seg['section']}` | {seg['topic']} | "
                f"`{seg['start']:.1f}s → {seg['end']:.1f}s` | `{seg['duration']:.1f}s` |"
            )
        lines.append("")

    return "\n".join(lines)


def _stream_subprocess(cmd: List[str], env: Dict[str, str], timeout_sec: int, quiet: bool) -> tuple[int, str]:
    """Chạy tiến trình con, stream log theo thời gian thực và gom đầy đủ stdout+stderr."""
    proc = subprocess.Popen(
        cmd,
        cwd=str(REPO_ROOT),
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )
    output_lines: List[str] = []
    start_t = time.monotonic()
    try:
        assert proc.stdout is not None
        for line in proc.stdout:
            output_lines.append(line)
            if not quiet:
                sys.stdout.write(line)
                sys.stdout.flush()
            if (time.monotonic() - start_t) > timeout_sec:
                proc.kill()
                output_lines.append(f"\n[AUTOTEST] TIMEOUT sau {timeout_sec}s\n")
                break
        exit_code = proc.wait(timeout=15)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()
        exit_code = -1
    return exit_code, "".join(output_lines)


def _read_duration_policy() -> tuple[bool, float]:
    cfg = load_yaml_config()
    dur_cfg = cfg.get("duration") or {}
    enforce = bool(dur_cfg.get("enforce_max_duration", True))
    max_dur = float(dur_cfg.get("max_duration", 420.0) or 0.0)
    return enforce and max_dur > 0, max_dur


def run_direct_cli_e2e(
    video_path: Path,
    reports_dir: Path,
    timeout_sec: int = 1200,
    quiet: bool = False,
) -> Dict[str, Any]:
    """Chạy full pipeline qua `python -m backend.ai.cli --analyze-backend --force` trong sandbox cô lập."""
    stem = sanitize_transcript_stem(video_path.name)
    run_id = f"{datetime.now().strftime('%Y%m%d_%H%M%S')}_{stem}_cli"
    run_dir = reports_dir / run_id
    sandbox_dir = run_dir / "sandbox"
    artifacts_dir = run_dir / "artifacts"
    artifacts_dir.mkdir(parents=True, exist_ok=True)

    duration = get_video_duration_seconds(str(video_path))
    if duration <= 0:
        duration = 180.0
    lesson_name = video_path.stem

    sandbox_video = sandbox_dir / "input" / video_path.name
    link_or_copy_video(video_path, sandbox_video)
    analyze_out = artifacts_dir / "analyze_result.json"

    env = os.environ.copy()
    env["AUTOCUT_WORK_DIR"] = str(sandbox_dir.resolve())
    env["PYTHONPATH"] = str(REPO_ROOT)
    env["PYTHONUNBUFFERED"] = "1"
    env["PYTHONIOENCODING"] = "utf-8"

    cmd = [
        sys.executable, "-m", "backend.ai.cli",
        "--analyze-backend",
        "--video-name", video_path.name,
        "--lesson", lesson_name,
        "--duration", f"{duration:.2f}",
        "--output", str(analyze_out),
        "--force",
    ]

    print(f"\n[AUTOTEST] Chế độ: DIRECT CLI (sandbox cô lập)")
    print(f"[AUTOTEST] Video : {video_path.name} ({video_path.stat().st_size / (1024 * 1024):.2f} MB | {duration:.2f}s)")
    print(f"[AUTOTEST] Report: {run_dir}\n")

    t0 = time.perf_counter()
    try:
        exit_code, log_text = _stream_subprocess(cmd, env=env, timeout_sec=timeout_sec, quiet=quiet)
        wall_elapsed = round(time.perf_counter() - t0, 2)
        atomic_write_text(run_dir / "pipeline.log", log_text)

        # Gom thành phẩm từ sandbox sang artifacts/ rồi xóa sandbox (không giữ hardlink video)
        for src_candidate, dst_name in (
            (sandbox_dir / "transcripts" / f"{stem}_transcript.json", f"{stem}_transcript.json"),
            (sandbox_dir / "segments" / f"segments_{stem}.json", f"segments_{stem}.json"),
            (sandbox_dir / "cache" / "llm_raw.json", "llm_raw.json"),
        ):
            if src_candidate.exists():
                shutil.copy2(src_candidate, artifacts_dir / dst_name)
    finally:
        if sandbox_dir.exists():
            shutil.rmtree(sandbox_dir, ignore_errors=True)

    payload = None
    if analyze_out.exists():
        try:
            payload = json.loads(analyze_out.read_text(encoding="utf-8"))
        except Exception:
            payload = None

    log_stats = parse_pipeline_log(log_text)
    enforce_max, max_dur = _read_duration_policy()
    evaluation = evaluate_artifacts(
        payload=payload,
        expected_duration=duration,
        exit_code=exit_code,
        log_stats=log_stats,
        enforce_max_duration=enforce_max,
        max_duration=max_dur,
    )
    if evaluation["summary"]["elapsed_sec"] <= 0:
        evaluation["summary"]["elapsed_sec"] = wall_elapsed

    report = {
        "run_id": run_id,
        "video": video_path.name,
        "mode": "cli",
        "artifacts_dir": str(artifacts_dir),
        **evaluation,
    }
    diff = compare_with_previous_report(reports_dir, report)
    if diff:
        report["diff_vs_previous"] = diff

    atomic_write_text(run_dir / "report.json", json.dumps(report, ensure_ascii=False, indent=2))
    atomic_write_text(run_dir / "report.md", render_markdown_report(report, diff))
    return report


def run_with_backend_e2e(
    video_path: Path,
    reports_dir: Path,
    backend_url: str = "http://localhost:8080",
    timeout_sec: int = 660,
) -> Dict[str, Any]:
    """Gọi HTTP POST /api/video/analyze tới Spring Boot (dùng hardlink tạm vào input/ + snapshot/restore sạch Git)."""
    stem = sanitize_transcript_stem(video_path.name)
    run_id = f"{datetime.now().strftime('%Y%m%d_%H%M%S')}_{stem}_backend"
    run_dir = reports_dir / run_id
    artifacts_dir = run_dir / "artifacts"
    artifacts_dir.mkdir(parents=True, exist_ok=True)

    duration = get_video_duration_seconds(str(video_path))
    if duration <= 0:
        duration = 180.0
    lesson_name = video_path.stem
    file_hash = compute_file_sha256(str(video_path))

    # Kiểm tra kết nối Backend trước khi chạm file
    base = backend_url.rstrip("/")
    try:
        with urllib.request.urlopen(f"{base}/api/video/config", timeout=5) as resp:
            if resp.status >= 400:
                raise RuntimeError(f"HTTP {resp.status}")
    except Exception as err:
        raise RuntimeError(
            f"Không kết nối được Spring Boot Backend tại {base} ({err}). "
            "Hãy khởi động backend trước hoặc bỏ cờ --with-backend để test trực tiếp AI CLI."
        ) from err

    repo_input_video = REPO_ROOT / "input" / video_path.name
    repo_transcript = REPO_ROOT / "transcripts" / f"{stem}_transcript.json"
    repo_segments = REPO_ROOT / "segments" / f"segments_{stem}.json"
    repo_cut_points = REPO_ROOT / "cut_points.json"
    repo_llm_raw = REPO_ROOT / "cache" / "llm_raw.json"
    repo_cache_hash = REPO_ROOT / "cache" / f"{file_hash}_transcript.json"

    guarded_files = [
        repo_transcript,
        repo_segments,
        repo_cut_points,
        repo_llm_raw,
        repo_cache_hash,
    ]
    created_input_link = not repo_input_video.exists()

    print(f"\n[AUTOTEST] Chế độ: WITH-BACKEND ({base}/api/video/analyze)")
    print(f"[AUTOTEST] Video : {video_path.name} ({video_path.stat().st_size / (1024 * 1024):.2f} MB | {duration:.2f}s)")
    print(f"[AUTOTEST] Report: {run_dir}\n")

    payload: Optional[Dict[str, Any]] = None
    exit_code = 0
    log_lines: List[str] = []
    t0 = time.perf_counter()

    with FileSnapshotGuard(guarded_files):
        try:
            if created_input_link:
                link_or_copy_video(video_path, repo_input_video)

            body = json.dumps({
                "videoName": video_path.name,
                "lesson": lesson_name,
                "duration": round(duration, 2),
                "force": True,
            }).encode("utf-8")
            req = urllib.request.Request(
                f"{base}/api/video/analyze",
                data=body,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            try:
                with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
                    raw_resp = resp.read().decode("utf-8")
                    payload = json.loads(raw_resp)
                    atomic_write_text(artifacts_dir / "analyze_result.json", raw_resp)
                    log_lines.append(f"[BACKEND] HTTP {resp.status} OK")
            except urllib.error.HTTPError as http_err:
                exit_code = http_err.code
                err_body = http_err.read().decode("utf-8", errors="ignore")
                log_lines.append(f"[BACKEND] HTTP {http_err.code}: {err_body}")
            except Exception as err:
                exit_code = 1
                log_lines.append(f"[BACKEND] ERROR: {err}")

            for src_candidate, dst_name in (
                (repo_transcript, f"{stem}_transcript.json"),
                (repo_segments, f"segments_{stem}.json"),
                (repo_cut_points, "cut_points.json"),
                (repo_llm_raw, "llm_raw.json"),
            ):
                if src_candidate.exists():
                    shutil.copy2(src_candidate, artifacts_dir / dst_name)
        finally:
            if created_input_link and repo_input_video.exists():
                try:
                    repo_input_video.unlink()
                except OSError:
                    pass

    wall_elapsed = round(time.perf_counter() - t0, 2)
    atomic_write_text(run_dir / "pipeline.log", "\n".join(log_lines) + "\n")

    enforce_max, max_dur = _read_duration_policy()
    evaluation = evaluate_artifacts(
        payload=payload,
        expected_duration=duration,
        exit_code=exit_code,
        log_stats={},
        enforce_max_duration=enforce_max,
        max_duration=max_dur,
    )
    evaluation["summary"]["elapsed_sec"] = wall_elapsed

    report = {
        "run_id": run_id,
        "video": video_path.name,
        "mode": "backend",
        "artifacts_dir": str(artifacts_dir),
        **evaluation,
    }
    diff = compare_with_previous_report(reports_dir, report)
    if diff:
        report["diff_vs_previous"] = diff

    atomic_write_text(run_dir / "report.json", json.dumps(report, ensure_ascii=False, indent=2))
    atomic_write_text(run_dir / "report.md", render_markdown_report(report, diff))
    return report


def discover_test_videos(video_name: Optional[str] = None) -> List[Path]:
    """Tìm danh sách video media trong `tests/video/`."""
    if not VIDEOS_DIR.exists():
        return []
    if video_name:
        target = VIDEOS_DIR / video_name
        return [target] if target.exists() and target.is_file() else []
    return sorted(
        p for p in VIDEOS_DIR.iterdir()
        if p.is_file() and p.suffix.lower() in MEDIA_EXTENSIONS
    )


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="AutoCut AI Pipeline E2E Autotest Harness")
    parser.add_argument("--video", default=None, help="Tên tệp video cụ thể trong tests/video/ (mặc định: chạy tất cả)")
    parser.add_argument("--with-backend", action="store_true", help="Gọi qua Java Spring Boot /api/video/analyze thay vì chạy thẳng Python CLI")
    parser.add_argument("--backend-url", default="http://localhost:8080", help="URL Spring Boot Backend (mặc định: http://localhost:8080)")
    parser.add_argument("--reports-dir", default=str(DEFAULT_REPORTS_DIR), help="Thư mục lưu báo cáo & artifacts cô lập")
    parser.add_argument("--timeout", type=int, default=None, help="Timeout mỗi video (giây)")
    parser.add_argument("--quiet", action="store_true", help="Tắt log realtime từ tiến trình AI, chỉ in báo cáo cuối")
    args = parser.parse_args(argv)

    videos = discover_test_videos(args.video)
    if not videos:
        print(f"[!] Không tìm thấy video test trong: {VIDEOS_DIR}")
        return 2

    reports_dir = Path(args.reports_dir).resolve()
    reports_dir.mkdir(parents=True, exist_ok=True)

    all_passed = True
    for video_path in videos:
        if args.with_backend:
            report = run_with_backend_e2e(
                video_path=video_path,
                reports_dir=reports_dir,
                backend_url=args.backend_url,
                timeout_sec=args.timeout or 660,
            )
        else:
            report = run_direct_cli_e2e(
                video_path=video_path,
                reports_dir=reports_dir,
                timeout_sec=args.timeout or 1200,
                quiet=args.quiet,
            )

        diff = report.get("diff_vs_previous")
        print("\n" + "=" * 72)
        print(render_markdown_report(report, diff))
        print(f"[+] Artifacts: {report['artifacts_dir']}")
        print(f"[+] Report MD: {Path(report['artifacts_dir']).parent / 'report.md'}")
        print("=" * 72)

        if not report["passed"]:
            all_passed = False

    return 0 if all_passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
