"""Unit tests (TDD) for LLM fallback pipeline: Gemini primary (refine & segment), optional SEGMENT_LLM, and Qwen Groq final fallback (openai/gpt-oss-* removed per updated spec)."""

import io
import json
import logging
import sys
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import backend.ai.config_loader as config_mod
import backend.ai.transcript_refiner as refiner_mod
from backend.ai.models import Sentence, TranscriptOutput
from backend.ai.transcript_refiner import TranscriptRefiner


class _FakeHTTPResponse:
    def __init__(self, payload: dict):
        self._body = json.dumps(payload).encode("utf-8")

    def read(self):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


@pytest.fixture(autouse=True)
def _isolate_default_ai_config(monkeypatch):
    """Đảm bảo unit test không phụ thuộc vào .env cục bộ trên máy lập trình viên."""
    monkeypatch.setattr(refiner_mod.default_ai_config, "groq_fallback_model", "qwen/qwen3.8-27b", raising=False)
    monkeypatch.setattr(
        refiner_mod.default_ai_config,
        "groq_api_url",
        "https://api.groq.com/openai/v1/chat/completions",
        raising=False,
    )
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_model", "gemini-3.5-flash-lite", raising=False)
    monkeypatch.setattr(refiner_mod.default_ai_config, "segment_llm_api_key", "", raising=False)
    monkeypatch.setattr(refiner_mod.default_ai_config, "segment_llm_api_url", "", raising=False)
    monkeypatch.setattr(refiner_mod.default_ai_config, "segment_llm_model", "", raising=False)


def test_config_defaults_groq_dual_models_and_removes_openrouter(monkeypatch):
    """Spec mới: AIConfig ưu tiên Gemini chính, chỉ giữ Qwen Groq dự phòng cuối (bỏ openai/gpt-oss-* và OpenRouter)."""
    monkeypatch.delenv("GROQ_API_KEY", raising=False)
    monkeypatch.delenv("WHISPER_API_KEY", raising=False)
    monkeypatch.delenv("GROQ_FALLBACK_MODEL", raising=False)
    monkeypatch.delenv("GROQ_API_URL", raising=False)
    monkeypatch.delenv("GEMINI_MODEL", raising=False)

    monkeypatch.setenv("GROQ_API_KEY", "gsk_from_groq_env")
    cfg = config_mod.AIConfig(config_dict={})
    assert cfg.groq_api_key == "gsk_from_groq_env"
    assert cfg.groq_fallback_model == "qwen/qwen3.8-27b"
    assert cfg.groq_api_url == "https://api.groq.com/openai/v1/chat/completions"
    assert cfg.gemini_model == "gemini-3.5-flash-lite"
    assert not hasattr(cfg, "groq_refine_model")
    assert not hasattr(cfg, "groq_segment_model")
    assert not hasattr(cfg, "openrouter_api_key")
    assert not hasattr(cfg, "openrouter_model")
    assert not hasattr(cfg, "openrouter_api_url")

    # Nếu chỉ có WHISPER_API_KEY (key Groq cũ), vẫn tự dùng làm groq_api_key
    monkeypatch.delenv("GROQ_API_KEY", raising=False)
    monkeypatch.setenv("WHISPER_API_KEY", "gsk_from_whisper_env")
    cfg_fallback = config_mod.AIConfig(config_dict={})
    assert cfg_fallback.groq_api_key == "gsk_from_whisper_env"


def test_refiner_builds_distinct_groq_priority_lists_for_refine_and_segment(monkeypatch):
    """Spec mới: Chau chuốt & phân đoạn ưu tiên chuỗi Gemini (flash-lite đầu) rồi Qwen Groq dự phòng cuối, bỏ openai/gpt-oss-*."""
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: object())

    refiner = TranscriptRefiner(
        api_key="fake-gemini-key",
        groq_api_key="gsk_fake_test",
    )

    expected_gemini = [
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash",
        "gemini-flash-latest",
        "gemini-pro-latest",
    ]
    assert refiner.refine_models_to_try == [*expected_gemini, "qwen/qwen3.8-27b"]
    assert refiner.segment_models_to_try == [*expected_gemini, "qwen/qwen3.8-27b"]
    assert refiner.models_to_try == refiner.refine_models_to_try
    assert refiner.model_name == "gemini-3.5-flash-lite"


def test_refiner_works_with_only_groq_key_without_gemini(monkeypatch):
    """Spec mới: Nếu chỉ có GROQ_API_KEY (không có GEMINI_API_KEY), chạy dự phòng bằng qwen/qwen3.8-27b (không dùng openai/gpt-oss-*)."""
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")
    monkeypatch.setattr(refiner_mod.default_ai_config, "groq_api_key", "gsk_only", raising=False)

    refiner = TranscriptRefiner()
    assert refiner.refine_models_to_try == ["qwen/qwen3.8-27b"]
    assert refiner.segment_models_to_try == ["qwen/qwen3.8-27b"]
    assert refiner.client is None


def test_refiner_falls_back_to_gemini_list_when_groq_key_missing(monkeypatch):
    """Nếu chưa cấu hình GROQ_API_KEY nhưng có GEMINI_API_KEY thì chạy thẳng danh sách Gemini."""
    monkeypatch.setattr(refiner_mod.default_ai_config, "groq_api_key", "", raising=False)
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: object())

    refiner = TranscriptRefiner(api_key="fake-gemini-key")
    expected_gemini = [
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash",
        "gemini-flash-latest",
        "gemini-pro-latest",
    ]
    assert refiner.refine_models_to_try == expected_gemini
    assert refiner.segment_models_to_try == expected_gemini
    assert refiner.model_name == "gemini-3.5-flash-lite"


def test_groq_dual_models_use_20b_for_refine_and_120b_for_segment(monkeypatch, caplog):
    """Spec mới: Khi chỉ có Groq key (dự phòng), refine và segment đều gọi qwen/qwen3.8-27b với User-Agent hợp lệ và log ASCII."""
    caplog.set_level(logging.INFO)
    captured_requests = []

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        captured_requests.append({
            "url": req.full_url,
            "auth": req.get_header("Authorization"),
            "ua": req.get_header("User-agent"),
            "timeout": timeout,
            "body": body,
        })
        prompt_text = body["messages"][0]["content"]
        if "Semantic Video Segmentation" in prompt_text:
            content = (
                "<think>Phân đoạn bài giảng từ S0001 đến S0002.</think>\n"
                "```json\n"
                + json.dumps({
                    "sections": [
                        {
                            "label": "Giới thiệu",
                            "topics": [
                                {
                                    "title": "Mở đầu khóa học",
                                    "slug": "mo-dau-khoa-hoc",
                                    "start_id": "S0001",
                                    "end_id": "S0002",
                                }
                            ],
                        }
                    ]
                }, ensure_ascii=False)
                + "\n```"
            )
        else:
            content = json.dumps({
                "sentences": [
                    {"start_id": "S0001", "end_id": "S0001", "text": "Xin chào các bạn."},
                    {"start_id": "S0002", "end_id": "S0002", "text": "Hôm nay ta học về JavaScript."},
                ]
            }, ensure_ascii=False)
        return _FakeHTTPResponse({
            "choices": [{"message": {"content": content}, "finish_reason": "stop"}]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(groq_api_key="gsk_test_dual")
    transcript = TranscriptOutput(
        video="demo.mp4",
        duration=20.0,
        sentences=[
            Sentence(id="S0001", start=0.0, end=10.0, text="xin chao cac ban"),
            Sentence(id="S0002", start=10.0, end=20.0, text="hom nay ta hoc ve javascript"),
        ],
    )

    refined = refiner.refine_transcript(transcript)
    assert [s.text for s in refined.sentences] == [
        "Xin chào các bạn.",
        "Hôm nay ta học về JavaScript.",
    ]

    segments_data = refiner.segment_transcript(refined, lesson_name="Demo JS", force_ai=True, max_retries=1)
    assert len(segments_data["segments"]) == 1
    assert segments_data["segments"][0]["topic"] == "Mở đầu khóa học"

    assert len(captured_requests) == 2
    assert all(r["url"] == "https://api.groq.com/openai/v1/chat/completions" for r in captured_requests)
    assert all(r["auth"] == "Bearer gsk_test_dual" for r in captured_requests)
    assert all(bool(r["ua"]) for r in captured_requests), "Groq request phải gửi User-Agent tránh Cloudflare 403"
    assert captured_requests[0]["body"]["model"] == "qwen/qwen3.8-27b"
    assert captured_requests[1]["body"]["model"] == "qwen/qwen3.8-27b"

    log_messages = [rec.getMessage() for rec in caplog.records]
    assert all(msg.isascii() for msg in log_messages), f"Log khong duoc co dau: {log_messages}"
    assert any("[GROQ]" in msg and "qwen/qwen3.8-27b" in msg for msg in log_messages)


def test_groq_segment_413_falls_back_to_other_groq_then_gemini(monkeypatch):
    """Spec mới: Khi toàn bộ chuỗi Gemini gặp 429/413 ở bước phân đoạn, tự rơi về Qwen Groq dự phòng cuối."""
    call_trace = []

    class FailingGeminiModels:
        def generate_content(self, model, contents, config):
            call_trace.append(("gemini", model))
            raise RuntimeError("429 RESOURCE_EXHAUSTED: Quota exceeded for Gemini")

    class FailingGeminiClient:
        models = FailingGeminiModels()

    def fallback_groq_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        call_trace.append(("groq", body["model"]))
        return _FakeHTTPResponse({
            "choices": [{
                "message": {
                    "content": json.dumps({
                        "sections": [
                            {
                                "label": "Lý thuyết",
                                "topics": [
                                    {"title": "Bài 1", "slug": "bai-1", "start_id": "S0001", "end_id": "S0002"}
                                ],
                            }
                        ]
                    })
                },
                "finish_reason": "stop",
            }]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fallback_groq_urlopen)
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: FailingGeminiClient())

    refiner = TranscriptRefiner(api_key="fake-gemini-key", groq_api_key="gsk_test")
    transcript = TranscriptOutput(
        video="long.mp4",
        duration=1200.0,
        sentences=[
            Sentence(id="S0001", start=0.0, end=600.0, text="Phần một."),
            Sentence(id="S0002", start=600.0, end=1200.0, text="Phần hai."),
        ],
    )
    seg = refiner.segment_transcript(transcript, lesson_name="Long", force_ai=True, max_retries=1)
    assert len(seg["segments"]) >= 1
    assert call_trace[-1] == ("groq", "qwen/qwen3.8-27b")
    assert all(prov == "gemini" for prov, _ in call_trace[:-1])
    assert "gemini-3.5-flash-lite" in refiner.exhausted_models
    assert "qwen/qwen3.8-27b" not in refiner.exhausted_models


def test_groq_refine_429_falls_back_to_120b_before_gemini(monkeypatch):
    """Spec mới: Khi gemini-3.5-flash-lite bị 429 ở bước chau chuốt, tự chuyển sang model Gemini tiếp theo trước khi đụng Groq Qwen."""
    call_trace = []

    class FallbackGeminiModels:
        def generate_content(self, model, contents, config):
            call_trace.append(("gemini", model))
            if model == "gemini-3.5-flash-lite":
                raise RuntimeError("429 RESOURCE_EXHAUSTED: Rate limit reached for tokens")
            class Resp:
                text = json.dumps({
                    "sentences": [{"start_id": "S0001", "end_id": "S0001", "text": "Câu đã sửa."}]
                })
            return Resp()

    class FallbackGeminiClient:
        models = FallbackGeminiModels()

    def never_called_groq(req, timeout=None):
        raise AssertionError("Không được gọi Groq Qwen khi model Gemini dự phòng vẫn thành công")

    monkeypatch.setattr(urllib.request, "urlopen", never_called_groq)
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: FallbackGeminiClient())

    refiner = TranscriptRefiner(api_key="fake-gemini-key", groq_api_key="gsk_test")
    tr = TranscriptOutput(
        video="demo.mp4",
        duration=10.0,
        sentences=[Sentence(id="S0001", start=0.0, end=10.0, text="cau chua sua")],
    )
    refined = refiner.refine_transcript(tr)
    assert [s.text for s in refined.sentences] == ["Câu đã sửa."]
    assert call_trace == [("gemini", "gemini-3.5-flash-lite"), ("gemini", "gemini-3.8-flash")]


def test_groq_invalid_key_skips_all_groq_models_and_falls_back_to_gemini(monkeypatch):
    """Spec mới: Nếu GEMINI_API_KEY trả về 401, bỏ qua toàn bộ model Gemini suốt phiên và chuyển thẳng sang Qwen Groq."""
    call_trace = []

    class BadKeyGeminiModels:
        def generate_content(self, model, contents, config):
            call_trace.append(("gemini", model))
            raise RuntimeError("401 UNAUTHENTICATED: Invalid API Key")

    class BadKeyGeminiClient:
        models = BadKeyGeminiModels()

    def ok_groq_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        call_trace.append(("groq", body["model"]))
        return _FakeHTTPResponse({
            "choices": [{"message": {"content": '{"sections": []}'}, "finish_reason": "stop"}]
        })

    monkeypatch.setattr(urllib.request, "urlopen", ok_groq_urlopen)
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: BadKeyGeminiClient())

    refiner = TranscriptRefiner(api_key="bad-gemini-key", groq_api_key="gsk_ok")
    resp = refiner._generate_with_fallback("prompt 1")
    assert resp is not None
    assert call_trace == [("gemini", "gemini-3.5-flash-lite"), ("groq", "qwen/qwen3.8-27b")]
    assert "gemini-3.5-flash-lite" in refiner._unavailable_models
    assert "gemini-3.8-flash" in refiner._unavailable_models
    assert "qwen/qwen3.8-27b" not in refiner._unavailable_models

    # Lần sau bỏ qua toàn bộ Gemini trong suốt phiên, đi thẳng Qwen Groq
    call_trace.clear()
    resp2 = refiner._generate_with_fallback("prompt 2")
    assert resp2 is not None
    assert call_trace == [("groq", "qwen/qwen3.8-27b")]


def test_groq_retries_without_response_format_on_400(monkeypatch):
    """Nếu model Groq từ chối response_format=json_object bằng HTTP 400, tự thử lại không kèm field đó."""
    attempts = []

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        attempts.append(body)
        if "response_format" in body:
            raise urllib.error.HTTPError(
                url=req.full_url,
                code=400,
                msg="Bad Request",
                hdrs={},
                fp=io.BytesIO(b'{"error": {"message": "response_format json_object is not supported"}}'),
            )
        return _FakeHTTPResponse({
            "choices": [{"message": {"content": '{"sections": []}'}, "finish_reason": "stop"}]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(groq_api_key="gsk_test")
    resp = refiner._generate_with_fallback("test prompt")
    assert resp is not None
    assert len(attempts) == 2
    assert "response_format" in attempts[0]
    assert "response_format" not in attempts[1]


def test_groq_refine_uses_smaller_batches_and_sequential_workers(monkeypatch):
    """Với Groq Free (8.000 TPM), refine_transcript tự chọn lô nhỏ (<=20 câu) và chạy tuần tự (1 worker) để tránh 429."""
    sentences = [
        Sentence(id=f"S{i:04d}", start=float(i * 2), end=float(i * 2 + 2), text=f"cau so {i}")
        for i in range(1, 46)
    ]
    transcript = TranscriptOutput(video="lecture.mp4", duration=100.0, sentences=sentences)

    lock = threading.Lock()
    active = 0
    max_active = 0
    batch_sizes = []

    def fake_urlopen(req, timeout=None):
        nonlocal active, max_active
        body = json.loads(req.data.decode("utf-8"))
        prompt = body["messages"][0]["content"]
        ids = [f"S{i:04d}" for i in range(1, 46) if f'"S{i:04d}"' in prompt]
        with lock:
            batch_sizes.append(len(ids))
            active += 1
            max_active = max(max_active, active)
        time.sleep(0.02)
        with lock:
            active -= 1
        return _FakeHTTPResponse({
            "choices": [{
                "message": {
                    "content": json.dumps({
                        "sentences": [{"start_id": sid, "end_id": sid, "text": f"Chuan {sid}."} for sid in ids]
                    })
                },
                "finish_reason": "stop",
            }]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(groq_api_key="gsk_test")
    result = refiner.refine_transcript(transcript)

    assert len(result.sentences) == 45
    assert max(batch_sizes) <= 20, f"Lô cho Groq phải <= 20 câu, thực tế: {batch_sizes}"
    assert max_active == 1, f"Groq mặc định phải chạy tuần tự 1 worker để tránh vượt 8K TPM, thực tế: {max_active}"


def test_groq_sends_low_reasoning_effort_only_for_gpt_oss_models(monkeypatch):
    """Chỉ gửi reasoning_effort='low' cho dòng openai/gpt-oss-* để tiết kiệm reasoning token; không gửi cho Qwen."""
    captured = []

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        captured.append(body)
        return _FakeHTTPResponse({
            "choices": [{"message": {"content": '{"sections": []}'}, "finish_reason": "stop"}]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    ref_gpt = TranscriptRefiner(groq_api_key="gsk_test", refine_model="openai/gpt-oss-20b")
    ref_gpt._generate_with_fallback("prompt 1")

    ref_qwen = TranscriptRefiner(groq_api_key="gsk_test", refine_model="qwen/qwen3.8-27b")
    ref_qwen._generate_with_fallback("prompt 2")

    assert captured[0]["model"] == "openai/gpt-oss-20b"
    assert captured[0].get("reasoning_effort") == "low"
    assert captured[1]["model"] == "qwen/qwen3.8-27b"
    assert "reasoning_effort" not in captured[1]


def test_groq_retries_without_response_format_on_json_validate_failed_400(monkeypatch):
    """Khi Groq trả HTTP 400 json_validate_failed / Failed to validate JSON, tự retry bỏ response_format."""
    attempts = []

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        attempts.append(body)
        if "response_format" in body:
            raise urllib.error.HTTPError(
                url=req.full_url,
                code=400,
                msg="Bad Request",
                hdrs={},
                fp=io.BytesIO(
                    b'{"error": {"message": "Failed to validate JSON. Please adjust your prompt.", "code": "json_validate_failed"}}'
                ),
            )
        return _FakeHTTPResponse({
            "choices": [{"message": {"content": '{"sentences": []}'}, "finish_reason": "stop"}]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(groq_api_key="gsk_test")
    resp = refiner._generate_with_fallback("test prompt")
    assert resp is not None
    assert len(attempts) == 2
    assert "response_format" in attempts[0]
    assert "response_format" not in attempts[1]


def test_refine_prompt_is_compact_without_indented_json_and_logs_max_tokens_once(monkeypatch, caplog):
    """Prompt chau chuốt phải gọn (không indent JSON, khung hướng dẫn < 900 ký tự) và không in lặp cảnh báo MAX_TOKENS."""
    caplog.set_level(logging.WARNING)
    captured_prompts = []

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        captured_prompts.append(body["messages"][0]["content"])
        return _FakeHTTPResponse({
            "choices": [{
                "message": {
                    "content": json.dumps({
                        "sentences": [
                            {"start_id": "S0001", "end_id": "S0001", "text": "Xin chào các bạn."},
                            {"start_id": "S0002", "end_id": "S0002", "text": "Hôm nay ta học Python."},
                        ]
                    })
                },
                "finish_reason": "length",
            }]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(groq_api_key="gsk_test")
    tr = TranscriptOutput(
        video="demo.mp4",
        duration=10.0,
        sentences=[
            Sentence(id="S0001", start=0.0, end=5.0, text="xin chao cac ban"),
            Sentence(id="S0002", start=5.0, end=10.0, text="hom nay ta hoc python"),
        ],
    )
    res = refiner.refine_transcript(tr)
    assert len(res.sentences) == 2
    assert len(captured_prompts) == 1

    prompt = captured_prompts[0]
    raw_input_len = sum(len(s.text) for s in tr.sentences)
    assert len(prompt) - raw_input_len < 900, f"Khung prompt chau chuốt vẫn quá dài ({len(prompt) - raw_input_len} ký tự)"
    assert '\n  {\n    "id":' not in prompt, "Không được dùng indent=2 lãng phí token trong JSON đầu vào"
    assert '{"id":"S0001"' in prompt and '{"id":"S0002"' in prompt

    max_tok_warnings = [rec.getMessage() for rec in caplog.records if "MAX_TOKENS" in rec.getMessage()]
    assert len(max_tok_warnings) == 1, f"Cảnh báo MAX_TOKENS chỉ được in 1 lần, thực tế: {len(max_tok_warnings)}"


def test_503_and_504_models_enter_cooldown_and_skip_redundant_retry_when_fallback_exists(monkeypatch):
    """Model bị 503/504 không retry lặp thừa khi còn ứng viên khác, và vào cooldown 60s để lô sau bỏ qua ngay."""
    called = []
    slept = []
    monkeypatch.setattr(refiner_mod.time, "sleep", lambda sec: slept.append(sec))

    class FakeGeminiModels:
        def generate_content(self, model, contents, config):
            called.append(model)
            if model == "gemini-3.5-flash":
                raise RuntimeError("503 UNAVAILABLE: This model is currently experiencing high demand.")
            if model == "gemini-3.8-flash":
                raise RuntimeError("504 DEADLINE_EXCEEDED: Deadline expired before operation could complete.")
            class Resp:
                text = '{"sentences": []}'
            return Resp()

    class FakeGeminiClient:
        models = FakeGeminiModels()

    refiner = object.__new__(TranscriptRefiner)
    refiner.models_to_try = ["gemini-3.5-flash", "gemini-3.8-flash", "gemini-3.5-flash-lite"]
    refiner.model_name = "gemini-3.5-flash"
    refiner.exhausted_models = set()
    refiner._unavailable_models = set()
    refiner._exhausted_at = {}
    refiner.client = FakeGeminiClient()

    resp1 = refiner._generate_with_fallback("lo 1")
    resp2 = refiner._generate_with_fallback("lo 2")
    assert resp1 is not None and resp2 is not None
    # Lô 1: thử mỗi model lỗi đúng 1 lần rồi sang flash-lite ngay (không sleep); lô 2: đi thẳng flash-lite
    assert called == ["gemini-3.5-flash", "gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.5-flash-lite"]
    assert slept == []
    assert "gemini-3.5-flash" in refiner.exhausted_models
    assert "gemini-3.8-flash" in refiner.exhausted_models


def test_refine_uses_fast_20s_timeout_while_segment_keeps_60s_timeout(monkeypatch):
    """Bước chau chuốt lô nhỏ dùng timeout ngắn (<=25s) tránh kẹt 504; bước phân đoạn giữ timeout >=60s (cả Gemini chính lẫn Groq Qwen fallback)."""
    groq_timeouts = []
    gemini_timeouts = []

    class Spy429GeminiModels:
        def generate_content(self, model, contents, config):
            http_opts = getattr(config, "http_options", None)
            t_ms = getattr(http_opts, "timeout", None) if http_opts is not None else None
            gemini_timeouts.append((model, t_ms))
            raise RuntimeError("429 RESOURCE_EXHAUSTED: Rate limit reached for tokens")

    class SpyGeminiClient:
        models = Spy429GeminiModels()

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        groq_timeouts.append((body["model"], timeout))
        prompt = body["messages"][0]["content"]
        if "Semantic Video Segmentation" in prompt:
            content = json.dumps({
                "sections": [{
                    "label": "Mở đầu",
                    "topics": [{"title": "Bài 1", "slug": "bai-1", "start_id": "S0001", "end_id": "S0002"}],
                }]
            })
        else:
            content = json.dumps({
                "sentences": [
                    {"start_id": "S0001", "end_id": "S0001", "text": "Câu một."},
                    {"start_id": "S0002", "end_id": "S0002", "text": "Câu hai."},
                ]
            })
        return _FakeHTTPResponse({
            "choices": [{"message": {"content": content}, "finish_reason": "stop"}]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: SpyGeminiClient())

    refiner = TranscriptRefiner(api_key="fake-gemini-key", groq_api_key="gsk_test")
    tr = TranscriptOutput(
        video="demo.mp4",
        duration=10.0,
        sentences=[
            Sentence(id="S0001", start=0.0, end=5.0, text="cau mot"),
            Sentence(id="S0002", start=5.0, end=10.0, text="cau hai"),
        ],
    )
    refined = refiner.refine_transcript(tr)
    # Gỡ cooldown Gemini giả lập để kiểm tra luôn timeout của segment trên cả Gemini lẫn Groq Qwen
    refiner.exhausted_models.clear()
    refiner._exhausted_at.clear()
    refiner.segment_transcript(refined, lesson_name="Demo", force_ai=True, max_retries=1)

    assert gemini_timeouts[0][1] is not None and gemini_timeouts[0][1] <= 25000.0, (
        f"Refine trên Gemini phải dùng timeout <=25000ms, thực tế: {gemini_timeouts}"
    )
    assert gemini_timeouts[-1][1] is not None and gemini_timeouts[-1][1] >= 60000.0, (
        f"Segment trên Gemini phải giữ timeout >=60000ms, thực tế: {gemini_timeouts}"
    )
    assert groq_timeouts[0][1] <= 25.0, f"Refine trên Groq phải dùng timeout <=25s, thực tế: {groq_timeouts}"
    assert groq_timeouts[-1][1] >= 60.0, f"Segment trên Groq phải giữ timeout >=60s, thực tế: {groq_timeouts}"


def test_refine_waits_for_earliest_cooldown_instead_of_skipping_remaining_batches(monkeypatch):
    """Khi toàn bộ model cùng đang cooldown ở giữa phiên, Refiner phải chờ model sắp hồi sớm nhất và xử lý đủ 100% lô."""
    waits = []
    called_models = []
    batch_calls = {"count": 0}

    orig_wait = threading.Event.wait

    def fake_event_wait(self, timeout=None):
        if timeout is not None and timeout > 0:
            waits.append(timeout)
            return False
        return orig_wait(self, timeout)

    monkeypatch.setattr(threading.Event, "wait", fake_event_wait)

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        model = body["model"]
        called_models.append(model)
        batch_calls["count"] += 1
        # Lượt 1: model cuối còn lại (qwen) dính 429 -> tất cả model rơi vào cooldown
        if batch_calls["count"] == 1:
            raise urllib.error.HTTPError(
                url=req.full_url,
                code=429,
                msg="Too Many Requests",
                hdrs={},
                fp=io.BytesIO(b'{"error": {"message": "Rate limit reached for model"}}'),
            )
        prompt = body["messages"][0]["content"]
        ids = [f"S{i:04d}" for i in range(1, 5) if f'"S{i:04d}"' in prompt]
        return _FakeHTTPResponse({
            "choices": [{
                "message": {
                    "content": json.dumps({
                        "sentences": [{"start_id": sid, "end_id": sid, "text": f"Da chau chuot {sid}."} for sid in ids]
                    })
                },
                "finish_reason": "stop",
            }]
        })

    class SpyGeminiModels:
        def generate_content(self, model, contents, config):
            called_models.append(model)
            ids = [f"S{i:04d}" for i in range(1, 5) if f'"S{i:04d}"' in contents]
            class Resp:
                text = json.dumps({
                    "sentences": [{"start_id": sid, "end_id": sid, "text": f"Da chau chuot {sid}."} for sid in ids]
                })
            return Resp()

    class SpyGeminiClient:
        models = SpyGeminiModels()

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: SpyGeminiClient())

    refiner = TranscriptRefiner(api_key="fake-gemini-key", groq_api_key="gsk_test")
    refiner.refine_models_to_try = ["gemini-3.5-flash-lite", "gemini-3.8-flash", "qwen/qwen3.8-27b"]
    refiner.models_to_try = list(refiner.refine_models_to_try)
    refiner._default_models_to_try = tuple(refiner.models_to_try)
    now = time.monotonic()
    # Giả lập: flash-lite còn 45s cooldown, 3.8-flash chỉ còn ~5s cooldown, qwen sắp bị 429 ở lô 1
    refiner.exhausted_models = {"gemini-3.5-flash-lite", "gemini-3.8-flash"}
    refiner._exhausted_at = {
        "gemini-3.5-flash-lite": now - 15.0,
        "gemini-3.8-flash": now - 55.0,
    }
    refiner._build_char_batches = lambda sents, **kw: [[sents[0], sents[1]], [sents[2], sents[3]]]

    tr = TranscriptOutput(
        video="long.mp4",
        duration=20.0,
        sentences=[
            Sentence(id="S0001", start=0.0, end=5.0, text="cau tho 1"),
            Sentence(id="S0002", start=5.0, end=10.0, text="cau tho 2"),
            Sentence(id="S0003", start=10.0, end=15.0, text="cau tho 3"),
            Sentence(id="S0004", start=15.0, end=20.0, text="cau tho 4"),
        ],
    )
    result = refiner.refine_transcript(tr, max_workers=1)

    # Phải chờ đúng khoảng ~5s cho gemini-3.8-flash hồi (không chờ 45s và không bỏ qua lô 1 hay lô 2)
    assert len(waits) == 1
    assert 3.0 <= waits[0] <= 8.0, f"Thời gian chờ phải khớp model sắp hồi sớm nhất (~5s), thực tế: {waits}"
    assert [s.text for s in result.sentences] == [
        "Da chau chuot S0001.",
        "Da chau chuot S0002.",
        "Da chau chuot S0003.",
        "Da chau chuot S0004.",
    ]
    assert called_models == ["qwen/qwen3.8-27b", "gemini-3.8-flash", "gemini-3.8-flash"]


def test_refine_does_not_wait_when_all_models_permanently_unavailable(monkeypatch):
    """Nếu mọi model đều unavailable vĩnh viễn (401/404), không được ngủ chờ mà fallback cục bộ ngay."""
    waits = []
    monkeypatch.setattr(threading.Event, "wait", lambda self, timeout=None: waits.append(timeout) or False)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(groq_api_key="gsk_test")
    refiner._unavailable_models = set(refiner.refine_models_to_try)

    tr = TranscriptOutput(
        video="demo.mp4",
        duration=5.0,
        sentences=[Sentence(id="S0001", start=0.0, end=5.0, text="cau tho goc")],
    )
    res = refiner.refine_transcript(tr, max_workers=1)
    assert waits == []
    assert [s.text for s in res.sentences] == ["Cau tho goc."]


def test_refine_stops_waiting_after_consecutive_post_cooldown_failures(monkeypatch):
    """Nếu mọi model đều hết quota ngày (chờ xong vẫn 429 liên tiếp), Refiner dừng chờ sớm thay vì ngủ lặp tới timeout."""
    waits = []
    monkeypatch.setattr(
        threading.Event,
        "wait",
        lambda self, timeout=None: (waits.append(timeout) or False) if timeout and timeout > 0 else False,
    )

    def always_429(req, timeout=None):
        raise urllib.error.HTTPError(
            url=req.full_url,
            code=429,
            msg="Too Many Requests",
            hdrs={},
            fp=io.BytesIO(b'{"error": {"message": "Daily token limit reached"}}'),
        )

    monkeypatch.setattr(urllib.request, "urlopen", always_429)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(groq_api_key="gsk_test")
    refiner._build_char_batches = lambda sents, **kw: [[s] for s in sents]

    tr = TranscriptOutput(
        video="daily_limit.mp4",
        duration=60.0,
        sentences=[
            Sentence(id=f"S{i:04d}", start=float(i * 5), end=float((i + 1) * 5), text=f"cau tho {i}")
            for i in range(1, 11)
        ],
    )
    res = refiner.refine_transcript(tr, max_workers=1)

    assert 1 <= len(waits) <= 3, f"Chỉ được chờ tối đa 3 lần thất bại liên tiếp, thực tế: {len(waits)}"
    assert len(res.sentences) == 10


def test_config_loads_optional_segment_llm_env_and_classifies_402(monkeypatch):
    """AIConfig nạp tùy chọn SEGMENT_LLM_* từ .env (mặc định rỗng) và phân loại lỗi 402 là hết quota."""
    monkeypatch.delenv("SEGMENT_LLM_API_KEY", raising=False)
    monkeypatch.delenv("SEGMENT_LLM_API_URL", raising=False)
    monkeypatch.delenv("SEGMENT_LLM_MODEL", raising=False)
    cfg_empty = config_mod.AIConfig(config_dict={})
    assert cfg_empty.segment_llm_api_key == ""
    assert cfg_empty.segment_llm_api_url == ""
    assert cfg_empty.segment_llm_model == ""

    monkeypatch.setenv("SEGMENT_LLM_API_KEY", "sk-custom-seg")
    monkeypatch.setenv("SEGMENT_LLM_API_URL", "https://api.xah.io/v1/chat/completions")
    monkeypatch.setenv("SEGMENT_LLM_MODEL", "pandaka/deepseek-v4.1-flash-1017")
    cfg = config_mod.AIConfig(config_dict={})
    assert cfg.segment_llm_api_key == "sk-custom-seg"
    assert cfg.segment_llm_api_url == "https://api.xah.io/v1/chat/completions"
    assert cfg.segment_llm_model == "pandaka/deepseek-v4.1-flash-1017"

    code, _ = config_mod.classify_ai_api_error(RuntimeError("HTTP 402 Payment Required: insufficient balance"))
    assert code == "TOKEN_OR_QUOTA_EXHAUSTED"


def test_custom_segment_llm_used_only_for_segment_not_refine(monkeypatch):
    """Spec mới: Model SEGMENT_LLM_* chỉ ưu tiên ở bước phân đoạn (segment); bước chau chuốt (refine) chạy bằng Gemini."""
    captured_http = []
    captured_gemini = []

    class FakeGeminiModels:
        def generate_content(self, model, contents, config):
            captured_gemini.append(model)
            class Resp:
                text = json.dumps({
                    "sentences": [
                        {"start_id": "S0001", "end_id": "S0001", "text": "Xin chào Web3."},
                        {"start_id": "S0002", "end_id": "S0002", "text": "Giải đáp câu hỏi."},
                    ]
                })
            return Resp()

    class FakeGeminiClient:
        models = FakeGeminiModels()

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        captured_http.append((req.full_url, req.get_header("Authorization"), body, timeout))
        return _FakeHTTPResponse({
            "choices": [{
                "message": {
                    "content": json.dumps({
                        "sections": [{
                            "label": "Hỏi đáp",
                            "topics": [{
                                "title": "Giải đáp Web3",
                                "slug": "giai-dap-web3",
                                "start_id": "S0001",
                                "end_id": "S0002",
                            }],
                        }]
                    })
                },
                "finish_reason": "stop",
            }]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.genai, "Client", lambda **kwargs: FakeGeminiClient())

    refiner = TranscriptRefiner(
        api_key="gem_test",
        groq_api_key="gsk_test",
        segment_llm_api_key="sk_xah_test",
        segment_llm_api_url="https://api.xah.io/v1/chat/completions",
        segment_llm_model="pandaka/deepseek-v4.1-flash-1017",
    )

    assert "pandaka/deepseek-v4.1-flash-1017" not in refiner.refine_models_to_try
    assert refiner.refine_models_to_try[0] == "gemini-3.5-flash-lite"
    assert refiner.segment_models_to_try[0] == "pandaka/deepseek-v4.1-flash-1017"
    assert refiner.segment_models_to_try[1] == "gemini-3.5-flash-lite"

    tr = TranscriptOutput(
        video="web3.mp4",
        duration=20.0,
        sentences=[
            Sentence(id="S0001", start=0.0, end=10.0, text="xin chao web3"),
            Sentence(id="S0002", start=10.0, end=20.0, text="giai dap cau hoi"),
        ],
    )
    refined = refiner.refine_transcript(tr, max_workers=1)
    seg_res = refiner.segment_transcript(refined, lesson_name="Web3", force_ai=True, max_retries=1)

    assert captured_gemini == ["gemini-3.5-flash-lite"]
    assert len(captured_http) == 1
    seg_url, seg_auth, seg_body, seg_timeout = captured_http[0]
    assert seg_url == "https://api.xah.io/v1/chat/completions"
    assert seg_auth == "Bearer sk_xah_test"
    assert seg_body["model"] == "pandaka/deepseek-v4.1-flash-1017"
    assert "response_format" not in seg_body
    assert seg_timeout is not None and seg_timeout >= 120.0
    assert seg_res["segments"][0]["topic"] == "Giải đáp Web3"


def test_custom_segment_llm_401_falls_back_to_groq_without_disabling_groq(monkeypatch):
    """Spec mới: Nếu endpoint SEGMENT_LLM lỗi 401 (khi không có Gemini), chỉ loại model đó và fallback sang Qwen Groq mà không vô hiệu hóa Groq."""
    called = []

    def fake_urlopen(req, timeout=None):
        body = json.loads(req.data.decode("utf-8"))
        called.append((req.full_url, body["model"]))
        if req.full_url == "https://api.xah.io/v1/chat/completions":
            raise urllib.error.HTTPError(
                url=req.full_url,
                code=401,
                msg="Unauthorized",
                hdrs={},
                fp=io.BytesIO(b'{"error": {"message": "Invalid API key"}}'),
            )
        return _FakeHTTPResponse({
            "choices": [{
                "message": {
                    "content": json.dumps({
                        "sections": [{
                            "label": "Giới thiệu",
                            "topics": [{
                                "title": "Mở đầu",
                                "slug": "mo-dau",
                                "start_id": "S0001",
                                "end_id": "S0001",
                            }],
                        }]
                    })
                },
                "finish_reason": "stop",
            }]
        })

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(refiner_mod.default_ai_config, "gemini_api_key", "")

    refiner = TranscriptRefiner(
        groq_api_key="gsk_test",
        segment_llm_api_key="sk_bad_xah",
        segment_llm_api_url="https://api.xah.io/v1/chat/completions",
        segment_llm_model="pandaka/deepseek-v4.1-flash-1017",
    )
    tr = TranscriptOutput(
        video="demo.mp4",
        duration=10.0,
        sentences=[Sentence(id="S0001", start=0.0, end=10.0, text="Xin chào các bạn.")],
    )
    seg_res = refiner.segment_transcript(tr, lesson_name="Demo", force_ai=True, max_retries=1)

    assert called == [
        ("https://api.xah.io/v1/chat/completions", "pandaka/deepseek-v4.1-flash-1017"),
        ("https://api.groq.com/openai/v1/chat/completions", "qwen/qwen3.8-27b"),
    ]
    assert "pandaka/deepseek-v4.1-flash-1017" in refiner._unavailable_models
    assert "qwen/qwen3.8-27b" not in refiner._unavailable_models
    assert seg_res["segments"][0]["topic"] == "Mở đầu"


def test_parse_json_response_accepts_sentence_and_section_arrays_and_rejects_invalid():
    """Gemini flash-lite hay trả mảng JSON [...] thay vì object; _parse_json_response phải bọc hợp lệ và vẫn từ chối mảng rác."""
    class _Resp:
        def __init__(self, text: str):
            self.text = text
            self.candidates = []

    sent_arr = json.dumps([{"start_id": "S0001", "end_id": "S0001", "text": "Xin chào JavaScript."}])
    assert refiner_mod._parse_json_response(_Resp(sent_arr), "gemini-3.5-flash-lite") == {
        "sentences": [{"start_id": "S0001", "end_id": "S0001", "text": "Xin chào JavaScript."}]
    }

    wrapped_arr = json.dumps([{"sentences": [{"start_id": "S0001", "end_id": "S0001", "text": "Ok."}]}])
    assert refiner_mod._parse_json_response(_Resp(wrapped_arr), "gemini-3.5-flash-lite") == {
        "sentences": [{"start_id": "S0001", "end_id": "S0001", "text": "Ok."}]
    }

    sec_arr = json.dumps([{"label": "Giới thiệu", "topics": [{"title": "Mở đầu", "start_id": "S0001", "end_id": "S0002"}]}])
    assert refiner_mod._parse_json_response(_Resp(sec_arr), "gemini-3.5-flash-lite") == {
        "sections": [{"label": "Giới thiệu", "topics": [{"title": "Mở đầu", "start_id": "S0001", "end_id": "S0002"}]}]
    }

    with pytest.raises(ValueError):
        refiner_mod._parse_json_response(_Resp("[]"), "gemini-3.5-flash-lite")
    with pytest.raises(ValueError):
        refiner_mod._parse_json_response(_Resp("[1, 2, 3]"), "gemini-3.5-flash-lite")




