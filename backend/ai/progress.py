"""Structured stdout progress emitter for the AutoCut Python AI pipeline.

Emits single-line JSON events prefixed with `@@PROGRESS@@ ` so the Spring Boot
backend can stream real, stage-by-stage progress to the frontend without relying
on fake percentage timers.
"""

from __future__ import annotations

import json
import sys
import threading
from typing import Any, Dict, Optional

PROGRESS_PREFIX = "@@PROGRESS@@ "
_WRITE_LOCK = threading.Lock()


def format_mmss(seconds: float) -> str:
    sec = max(0, int(round(seconds)))
    hours, rem = divmod(sec, 3600)
    minutes, secs = divmod(rem, 60)
    if hours > 0:
        return f"{hours:02d}:{minutes:02d}:{secs:02d}"
    return f"{minutes:02d}:{secs:02d}"


def format_progress_line(
    percent: float,
    stage: str,
    message: str,
    current: Optional[int] = None,
    total: Optional[int] = None,
    detail: Optional[str] = None,
) -> str:
    clamped = round(max(0.0, min(100.0, float(percent))), 1)
    payload: Dict[str, Any] = {
        "percent": clamped,
        "stage": str(stage or "prepare"),
        "message": str(message or "").strip(),
    }
    if current is not None:
        payload["current"] = int(current)
    if total is not None and int(total) > 0:
        payload["total"] = int(total)
    if detail:
        payload["detail"] = str(detail).strip()
    return f"{PROGRESS_PREFIX}{json.dumps(payload, ensure_ascii=False, separators=(',', ':'))}"


def emit_progress(
    percent: float,
    stage: str,
    message: str,
    current: Optional[int] = None,
    total: Optional[int] = None,
    detail: Optional[str] = None,
) -> None:
    """Thread-safe write of a structured progress line to stdout."""
    line = format_progress_line(
        percent=percent,
        stage=stage,
        message=message,
        current=current,
        total=total,
        detail=detail,
    )
    try:
        with _WRITE_LOCK:
            sys.stdout.write(f"\n{line}\n")
            sys.stdout.flush()
    except Exception:
        # Never break the AI pipeline if stdout pipe is unavailable
        pass

