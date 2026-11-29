"""Phase 3 TDD Tests: Config sync (max_duration/retries/outline), Pydantic LLMOutput validation,
Timeline Anchors, Windowed Segmentation for very long videos, and Token/Latency Observability."""

import json
import logging
import sys
from pathlib import Path
from types import SimpleNamespace
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


def test_segment_transcript_validates_llm_output_with_pydantic_and_rejects_malformed_ids():
    """Đầu ra LLM thiếu cấu trúc hoặc sai định dạng mã câu phải bị Pydantic LLMOutput phát hiện/chặn trước khi xuất."""
    from backend.ai.models import Sentence, TranscriptOutput
    from backend.ai.transcript_refiner import TranscriptRefiner

    sentences = [
        Sentence(id=f"S{i:04d}", start=float((i - 1) * 5), end=float(i * 5), text=f"Nội dung câu số {i}.")
        for i in range(1, 7)
    ]
    transcript = TranscriptOutput(video="pydantic_check.mp4", duration=30.0, sentences=sentences)

    # Lần 1 trả topic thiếu start_id/end_id hợp lệ (rỗng) -> code cũ vẫn chấp nhận tạo raw_topics rác,
    # còn code mới validate bằng Pydantic LLMOutput phải chặn và retry sang lần 2.
    calls = {"n": 0}

    def fake_generate(prompt: str, **kw):
        calls["n"] += 1
        if calls["n"] == 1:
            return SimpleNamespace(
                text=json.dumps({
                    "sections": [
                        {
                            "label": "Lý thuyết",
                            "topics": [
                                {"title": "Chủ đề lỗi", "slug": "loi", "start_id": "", "end_id": ""}
                            ],
                        }
                    ]
                })
            )
        return SimpleNamespace(
            text=json.dumps({
                "sections": [
                    {
                        "label": "Lý thuyết",
                        "topics": [
                            {"title": "Kiến thức cốt lõi", "slug": "", "start_id": "S0001", "end_id": "S0006"}
                        ],
                    }
                ]
            })
        )

    refiner = object.__new__(TranscriptRefiner)
    refiner.models_to_try = ["gemini-3.5-flash-lite"]
    refiner.model_name = "gemini-3.5-flash-lite"
    refiner._generate_with_fallback = fake_generate

    res = TranscriptRefiner.segment_transcript(refiner, transcript, lesson_name="Test", force_ai=True, max_retries=2)
    assert calls["n"] == 2, "Lần 1 trả cấu trúc sai phải bị Pydantic reject và retry sang lần 2"
    assert len(res["segments"]) == 1
    assert res["segments"][0]["slug"] == "kien-thuc-cot-loi"


def test_segment_prompt_includes_compact_timeline_anchors_and_optional_outline():
    """Video >= 2 phút phải chèn dòng MỐC THỜI GIAN THAM CHIẾU siêu gọn mà không thêm [start-end] vào từng dòng câu."""
    from backend.ai.models import Sentence, TranscriptOutput
    from backend.ai.transcript_refiner import TranscriptRefiner

    sentences = [
        Sentence(id=f"S{i:04d}", start=float((i - 1) * 20), end=float(i * 20), text=f"Nội dung bài giảng mục {i}.")
        for i in range(1, 37)  # 36 * 20s = 720s (12 phút)
    ]
    transcript = TranscriptOutput(video="anchors.mp4", duration=720.0, sentences=sentences)

    captured = []

    def fake_generate(prompt: str, **kw):
        captured.append(prompt)
        return SimpleNamespace(
            text=json.dumps({
                "sections": [
                    {
                        "label": "Lý thuyết",
                        "topics": [
                            {"title": "Phần một", "slug": "phan-mot", "start_id": "S0001", "end_id": "S0018"},
                            {"title": "Phần hai", "slug": "phan-hai", "start_id": "S0019", "end_id": "S0036"},
                        ],
                    }
                ]
            })
        )

    refiner = object.__new__(TranscriptRefiner)
    refiner.models_to_try = ["gemini-3.5-flash-lite"]
    refiner.model_name = "gemini-3.5-flash-lite"
    refiner._generate_with_fallback = fake_generate

    TranscriptRefiner.segment_transcript(
        refiner,
        transcript,
        lesson_name="Anchors",
        max_part_duration=0.0,
        outline_text="1. Biến và kiểu dữ liệu\n2. Vòng lặp for",
        force_ai=True,
        max_retries=1,
    )

    assert len(captured) == 1
    prompt_text = captured[0]
    assert "MỐC THỜI GIAN THAM CHIẾU:" in prompt_text
    assert "S0001=00:00" in prompt_text
    assert "S0036=" in prompt_text
    assert "[0.0s-20.0s]" not in prompt_text
    assert "Biến và kiểu dữ liệu" in prompt_text
    # Khi max_part_duration=0, không cưỡng chế chia thành (Phần 1), (Phần 2) theo trần 7 phút
    assert "KHÔNG cưỡng chế cắt cứng" in prompt_text


def test_cli_run_backend_analysis_respects_config_yaml_duration_and_retries(tmp_path, monkeypatch):
    """Runtime run_backend_analysis phải đọc duration.enforce_max_duration / max_duration và segmentation.llm_max_retries từ config.yaml."""
    import backend.ai.cli as cli_mod
    import backend.ai.config_loader as config_mod
    import backend.ai.transcript_refiner as refiner_mod
    from backend.ai.models import Sentence, TranscriptOutput

    dummy_transcript = TranscriptOutput(
        video="long_topic.mp4",
        duration=900.0,
        sentences=[
            Sentence(id=f"S{i:04d}", start=float((i - 1) * 15), end=float(i * 15), text=f"Câu bài giảng {i}.")
            for i in range(1, 61)
        ],
    )

    monkeypatch.setattr(cli_mod, "SEGMENTS_DIR", tmp_path / "segments")
    monkeypatch.setattr(cli_mod, "_find_matching_transcript_or_video", lambda **kw: dummy_transcript)
    monkeypatch.delenv("PYTEST_CURRENT_TEST", raising=False)

    monkeypatch.setattr(
        config_mod.default_ai_config,
        "raw_config",
        {
            "duration": {"enforce_max_duration": False, "max_duration": 0},
            "segmentation": {"llm_max_retries": 4},
        },
    )

    captured_kwargs = {}

    class SpyRefiner:
        def __init__(self, **kw):
            pass

        def segment_transcript(self, transcript, **kw):
            captured_kwargs.update(kw)
            return {
                "video": transcript.video,
                "lesson": kw.get("lesson_name", ""),
                "mode": "analyzed",
                "reviewed": False,
                "segments": [
                    {
                        "id": "seg_ai_01",
                        "section_no": 1,
                        "section": "01_ly-thuyet",
                        "topic_no": 1,
                        "topic": "Chủ đề dài 15 phút",
                        "slug": "chu-de-dai-15-phut",
                        "start_id": "S0001",
                        "end_id": "S0060",
                        "start": 0.0,
                        "end": 900.0,
                        "parts": [{"part": 1, "start": 0.0, "end": 900.0, "file": "01_chu-de-dai-15-phut.mp4"}],
                    }
                ],
            }

        def get_metrics_summary(self):
            return {"calls": 1, "prompt_tokens": 500, "completion_tokens": 120, "total_tokens": 620, "models_used": ["openai/gpt-oss-120b"]}

    monkeypatch.setattr(refiner_mod, "TranscriptRefiner", SpyRefiner)

    out_path = tmp_path / "out.json"
    cli_mod.run_backend_analysis("long_topic.mp4", "BaiDai", None, 900.0, str(out_path))

    assert captured_kwargs.get("max_part_duration") == 0.0
    assert captured_kwargs.get("max_retries") == 4
    payload = json.loads(out_path.read_text(encoding="utf-8"))
    assert payload["status"] == "SUCCESS"
    assert len(payload["segmentsData"]["segments"]) == 1


def test_windowed_segmentation_handles_very_long_transcript_without_truncating_sentences(monkeypatch):
    """Khi bật enable_windowed=True trên transcript dài vượt max_llm_chars, phải chia cửa sổ và ghép liền mạch mà không cắt cụt lời thoại."""
    import backend.ai.transcript_refiner as refiner_mod
    from backend.ai.models import Sentence, TranscriptOutput
    from backend.ai.transcript_refiner import TranscriptRefiner

    # 300 câu * ~100 chars = ~30,000 chars; đặt max_llm_chars=12,000 để buộc phải chia nhiều cửa sổ
    sentences = [
        Sentence(
            id=f"S{i:04d}",
            start=float((i - 1) * 10),
            end=float(i * 10),
            text=f"Đây là câu bài giảng lập trình chi tiết số {i} giải thích tường tận cú pháp và ví dụ thực tế trong dự án.",
        )
        for i in range(1, 301)
    ]
    transcript = TranscriptOutput(video="mega_course.mp4", duration=3000.0, sentences=sentences)

    captured_prompts = []

    def fake_generate(prompt: str, **kw):
        captured_prompts.append(prompt)
        # Trích first_id và last_id từ prompt cửa sổ để trả về 1 topic phủ trọn cửa sổ đó
        import re
        ids = re.findall(r"^(S\d{4,5}):", prompt, flags=re.MULTILINE)
        assert ids, "Prompt cửa sổ phải chứa danh sách mã câu"
        first_sid, last_sid = ids[0], ids[-1]
        win_no = len(captured_prompts)
        return SimpleNamespace(
            text=json.dumps({
                "sections": [
                    {
                        "label": "Lý thuyết",
                        "topics": [
                            {
                                "title": f"Chủ đề cửa sổ {win_no}",
                                "slug": f"chu-de-cua-so-{win_no}",
                                "start_id": first_sid,
                                "end_id": last_sid,
                            }
                        ],
                    }
                ]
            })
        )

    orig_cfg = refiner_mod.default_ai_config.raw_config
    monkeypatch.setattr(
        refiner_mod.default_ai_config,
        "raw_config",
        {
            **orig_cfg,
            "segmentation": {**orig_cfg.get("segmentation", {}), "max_llm_chars": 12000},
        },
    )
    refiner = object.__new__(TranscriptRefiner)
    refiner.models_to_try = ["gemini-3.5-flash-lite"]
    refiner.model_name = "gemini-3.5-flash-lite"
    refiner._generate_with_fallback = fake_generate

    res = TranscriptRefiner.segment_transcript(
        refiner,
        transcript,
        lesson_name="MegaCourse",
        max_part_duration=0.0,
        force_ai=True,
        max_retries=1,
        enable_windowed=True,
    )

    assert len(captured_prompts) >= 3, f"Phải chia >= 3 cửa sổ với budget 12k, thực tế: {len(captured_prompts)}"
    # Không câu nào bị cắt cụt bằng dấu '…'
    for p in captured_prompts:
        assert "trong dự án." in p
        assert "…" not in p.split("DANH SÁCH CÂU TRANSCRIPT:")[-1]

    segs = res["segments"]
    assert len(segs) == len(captured_prompts)
    assert segs[0]["start"] == 0.0
    assert segs[-1]["end"] == 3000.0
    for prev_seg, next_seg in zip(segs, segs[1:]):
        assert prev_seg["end"] == pytest.approx(next_seg["start"], abs=0.01)


def test_refiner_tracks_token_usage_metrics_from_groq_and_gemini_and_logs_cli_summary(tmp_path, monkeypatch, caplog):
    """Observability: Refiner cộng dồn token usage từ Groq và Gemini; cli.run_backend_analysis log 1 dòng [CLI] Metrics."""
    import urllib.request
    import backend.ai.cli as cli_mod
    import backend.ai.transcript_refiner as refiner_mod
    from backend.ai.models import Sentence, TranscriptOutput
    from backend.ai.transcript_refiner import TranscriptRefiner

    # 1. Test Groq usage tracking qua _call_groq + _try_candidate_models
    class FakeGroqHttpResp:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def read(self):
            return json.dumps({
                "choices": [
                    {
                        "message": {
                            "content": json.dumps({
                                "sentences": [{"start_id": "S0001", "end_id": "S0001", "text": "Xin chào các bạn."}]
                            })
                        },
                        "finish_reason": "stop",
                    }
                ],
                "usage": {"prompt_tokens": 120, "completion_tokens": 35, "total_tokens": 155},
            }).encode("utf-8")

    monkeypatch.setattr(urllib.request, "urlopen", lambda req, timeout=60: FakeGroqHttpResp())

    refiner = TranscriptRefiner(api_key="", groq_api_key="gsk_fake_key")
    t = TranscriptOutput(
        video="metrics.mp4",
        duration=5.0,
        sentences=[Sentence(id="S0001", start=0.0, end=5.0, text="xin chao cac ban")],
    )
    refiner.refine_transcript(t)
    summary = refiner.get_metrics_summary()
    assert summary["calls"] == 1
    assert summary["prompt_tokens"] == 120
    assert summary["completion_tokens"] == 35
    assert summary["total_tokens"] == 155
    assert "openai/gpt-oss-20b" in summary["models_used"]

    # 2. Test Gemini usage_metadata tracking
    class FakeGeminiModels:
        def generate_content(self, model, contents, config):
            return SimpleNamespace(
                text='{"sections":[{"label":"Giới thiệu","topics":[{"title":"Mở đầu","slug":"mo-dau","start_id":"S0001","end_id":"S0001"}]}]}',
                candidates=[SimpleNamespace(finish_reason="STOP")],
                usage_metadata=SimpleNamespace(prompt_token_count=200, candidates_token_count=60, total_token_count=260),
            )

    refiner_g = object.__new__(TranscriptRefiner)
    refiner_g.models_to_try = ["gemini-3.5-flash-lite"]
    refiner_g.model_name = "gemini-3.5-flash-lite"
    refiner_g.exhausted_models = set()
    refiner_g._unavailable_models = set()
    refiner_g.client = SimpleNamespace(models=FakeGeminiModels())
    refiner_g.segment_transcript(t, lesson_name="Metrics", force_ai=True, max_retries=1)
    g_summary = refiner_g.get_metrics_summary()
    assert g_summary["prompt_tokens"] == 200
    assert g_summary["completion_tokens"] == 60
    assert g_summary["total_tokens"] == 260

    # 3. Test CLI log dòng tổng kết [CLI] Metrics
    monkeypatch.setattr(cli_mod, "SEGMENTS_DIR", tmp_path / "segments")
    monkeypatch.setattr(cli_mod, "_find_matching_transcript_or_video", lambda **kw: t)
    monkeypatch.setattr(refiner_mod, "TranscriptRefiner", lambda **kw: refiner_g)

    with caplog.at_level(logging.INFO, logger="AutoCut.AI.CLI"):
        cli_mod.run_backend_analysis("metrics.mp4", "Metrics", None, 5.0, str(tmp_path / "out.json"))

    assert any("[CLI] Metrics:" in rec.getMessage() and "tokens=" in rec.getMessage() for rec in caplog.records)
