import json
from unittest.mock import patch

from backend.ai.models import Sentence, TranscriptOutput
from backend.ai.progress import PROGRESS_PREFIX, emit_progress, format_progress_line


def _extract_progress_events(stdout_text: str):
    events = []
    for line in stdout_text.splitlines():
        idx = line.find(PROGRESS_PREFIX)
        if idx >= 0:
            payload = line[idx + len(PROGRESS_PREFIX):].strip()
            if payload:
                events.append(json.loads(payload))
    return events


def test_format_and_emit_progress_clamps_and_serializes(capsys):
    line_low = format_progress_line(-10, "prepare", "Khởi tạo")
    assert line_low.startswith(PROGRESS_PREFIX)
    ev_low = json.loads(line_low[len(PROGRESS_PREFIX):])
    assert ev_low["percent"] == 0.0
    assert ev_low["stage"] == "prepare"

    emit_progress(125.7, "refine", "Đang hiệu đính lô 3/5", current=3, total=5)
    out = capsys.readouterr().out
    events = _extract_progress_events(out)
    assert len(events) == 1
    assert events[0]["percent"] == 100.0
    assert events[0]["stage"] == "refine"
    assert events[0]["current"] == 3
    assert events[0]["total"] == 5
    assert "3/5" in events[0]["message"]


def test_groq_chunked_transcribe_emits_per_chunk_progress(capsys, tmp_path):
    from backend.ai import groq_service

    fake_audio = tmp_path / "long_video.mp4"
    fake_audio.write_bytes(b"fake")

    with (
        patch.object(groq_service, "CACHE_DIR", tmp_path),
        patch.object(groq_service.subprocess, "run") as mock_run,
        patch.object(
            groq_service,
            "call_groq_whisper_api",
            return_value={"segments": [{"start": 0.0, "end": 5.0, "text": "Xin chào"}]},
        ),
    ):
        mock_run.return_value = None
        res = groq_service.transcribe_audio_in_chunks(
            audio_path=str(fake_audio),
            api_key="gsk_test_key",
            total_duration=3000.0,  # 50 min -> 3 chunks of 20 min
            chunk_len_sec=1200.0,
        )

    assert len(res["segments"]) == 3
    events = _extract_progress_events(capsys.readouterr().out)
    transcribe_events = [e for e in events if e.get("stage") == "transcribe"]
    assert len(transcribe_events) >= 3
    assert any(e.get("current") == 1 and e.get("total") == 3 for e in transcribe_events)
    assert any(e.get("current") == 3 and e.get("total") == 3 for e in transcribe_events)
    assert transcribe_events[-1]["percent"] >= 40.0
    assert transcribe_events[-1]["percent"] <= 42.0


def test_refiner_emits_per_batch_progress_and_segment_progress(capsys):
    from backend.ai.transcript_refiner import TranscriptRefiner

    sentences = [
        Sentence(id=f"S{i:04d}", start=float((i - 1) * 5), end=float(i * 5), text=f"Câu thoại bài giảng số {i}.")
        for i in range(1, 56)
    ]
    transcript = TranscriptOutput(video="lesson.mp4", duration=275.0, sentences=sentences)

    refiner = object.__new__(TranscriptRefiner)
    refiner.models_to_try = []
    refiner.refine_models_to_try = []
    refiner.model_name = "mock"
    refiner._refine_single_batch = lambda idx, batch, *a, **kw: [
        {"start": s.start, "end": s.end, "text": s.text} for s in batch
    ]

    refined = refiner.refine_transcript(transcript, max_workers=1)
    assert len(refined.sentences) == 55

    refine_events = [e for e in _extract_progress_events(capsys.readouterr().out) if e.get("stage") == "refine"]
    assert len(refine_events) >= 3
    assert any(e.get("total", 0) >= 2 for e in refine_events)
    assert refine_events[0]["percent"] >= 42.0
    assert refine_events[-1]["percent"] == 72.0

    seg_res = refiner.segment_transcript(refined, lesson_name="Bài học thử", force_ai=False)
    assert len(seg_res["segments"]) >= 1
    seg_events = [e for e in _extract_progress_events(capsys.readouterr().out) if e.get("stage") == "segment"]
    assert len(seg_events) >= 2
    assert seg_events[0]["percent"] >= 72.0
    assert seg_events[-1]["percent"] == 93.0
