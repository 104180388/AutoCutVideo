"""Phase 1 TDD Tests: Stability, Security (SSRF), Atomic Write, Cache & Config sync for AI module."""

import json
import os
import sys
from pathlib import Path
from types import SimpleNamespace
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


def test_classify_ai_api_error_does_not_misclassify_generic_token_errors():
    from backend.ai.config_loader import classify_ai_api_error

    # Các lỗi 400/JSON không liên quan tới hết quota không được xếp vào TOKEN_OR_QUOTA_EXHAUSTED
    code_json, _ = classify_ai_api_error(
        RuntimeError("HTTP 400 Bad Request: unexpected token '<' in JSON payload")
    )
    assert code_json == "API_ERROR", f"Lỗi parse JSON bị phân loại nhầm thành {code_json}"

    code_param, _ = classify_ai_api_error(
        RuntimeError("HTTP 400 Bad Request: invalid parameter 'max_tokens': must be positive integer")
    )
    assert code_param == "API_ERROR", f"Lỗi sai tham số 400 bị phân loại nhầm thành {code_param}"

    # Các lỗi thực sự hết token/quota vẫn phải nhận diện chính xác
    for quota_msg in (
        "429 RESOURCE_EXHAUSTED: You exceeded your current quota",
        "HTTP 413 Payload Too Large: Request too large for model on tokens per minute (TPM)",
        "HTTP 402 Payment Required: insufficient balance",
        "Request exceeds context_length limit (128000 tokens exceeds max)",
        "Error: tokens per minute limit reached",
    ):
        code, _ = classify_ai_api_error(RuntimeError(quota_msg))
        assert code == "TOKEN_OR_QUOTA_EXHAUSTED", f"Phải nhận diện quota cho: {quota_msg}"

    code_auth, _ = classify_ai_api_error(RuntimeError("401 Unauthorized: invalid auth token"))
    assert code_auth == "API_KEY_ERROR"


def test_is_safe_remote_url_blocks_ssrf_targets(monkeypatch):
    from backend.ai import cli

    # Mock DNS resolution cho domain công khai và domain trỏ về IP nội bộ
    def fake_getaddrinfo(host, port, *args, **kwargs):
        if host == "pub.example.com":
            return [(2, 1, 6, "", ("93.184.216.34", 443))]
        if host == "rebind.example.com":
            return [(2, 1, 6, "", ("127.0.0.1", 80))]
        raise OSError("DNS lookup failed")

    monkeypatch.setattr(cli.socket, "getaddrinfo", fake_getaddrinfo)

    assert cli.is_safe_remote_url("https://pub.example.com/lecture.mp4") is True
    assert cli.is_safe_remote_url("http://pub.example.com/lecture.mp4") is True

    for blocked in (
        "file:///etc/passwd",
        "ftp://pub.example.com/lecture.mp4",
        "http://localhost:8080/api/video/stream/abc",
        "http://127.0.0.1:8080/video.mp4",
        "http://169.254.169.254/latest/meta-data/",
        "http://10.0.0.12/internal.mp4",
        "http://172.16.5.4/internal.mp4",
        "http://192.168.1.10/internal.mp4",
        "http://[::1]:8080/video.mp4",
        "http://rebind.example.com/video.mp4",
        "http://metadata.internal/secret",
    ):
        assert cli.is_safe_remote_url(blocked) is False, f"Phải chặn URL nội bộ/không hợp lệ: {blocked}"


def test_cli_blocks_unsafe_url_from_invoking_ffmpeg(tmp_path, monkeypatch):
    from backend.ai import cli

    monkeypatch.setattr(cli, "PROJECT_ROOT", tmp_path)
    monkeypatch.setattr(cli, "TRANSCRIPTS_DIR", tmp_path / "transcripts")
    (tmp_path / "cache").mkdir()

    ffmpeg_called = False

    def fake_run(*args, **kwargs):
        nonlocal ffmpeg_called
        ffmpeg_called = True
        raise AssertionError("Không được gọi ffmpeg với URL SSRF!")

    import subprocess
    monkeypatch.setattr(subprocess, "run", fake_run)
    monkeypatch.delenv("PYTEST_CURRENT_TEST", raising=False)

    res = cli._find_matching_transcript_or_video(
        video_name="missing.mp4",
        lesson="Test",
        file_hash=None,
        duration=60.0,
        force=True,
        url="http://169.254.169.254/latest/meta-data/",
    )
    assert ffmpeg_called is False
    assert res.sentences == []


def test_atomic_write_text_replaces_cleanly_and_preserves_original_on_error(tmp_path, monkeypatch):
    from backend.ai.config_loader import atomic_write_text

    target = tmp_path / "sub" / "data.json"
    atomic_write_text(target, '{"v": 1}')
    assert target.read_text(encoding="utf-8") == '{"v": 1}'
    assert [p.name for p in target.parent.iterdir()] == ["data.json"]

    # Giả lập lỗi giữa chừng khi os.replace -> giữ nguyên nội dung cũ & dọn file tạm
    def fail_replace(src, dst):
        raise OSError("Simulated disk full")

    monkeypatch.setattr(os, "replace", fail_replace)
    with pytest.raises(OSError):
        atomic_write_text(target, '{"v": 2}')

    assert target.read_text(encoding="utf-8") == '{"v": 1}'
    assert [p.name for p in target.parent.iterdir()] == ["data.json"]


def test_find_matching_video_strict_stem_no_cache_scan_and_cleans_temp_url_audio(tmp_path, monkeypatch):
    from backend.ai import cli
    from backend.ai.models import Sentence, TranscriptOutput
    import subprocess

    monkeypatch.setattr(cli, "PROJECT_ROOT", tmp_path)
    monkeypatch.setattr(cli, "TRANSCRIPTS_DIR", tmp_path / "transcripts")
    uploads = tmp_path / "uploads"
    cache = tmp_path / "cache"
    uploads.mkdir()
    cache.mkdir()

    # Tạo bai10.mp4 trong uploads và bai1.mp4 trong cache -> tìm bai1.mp4 KHÔNG được khớp cả 2!
    (uploads / "bai10.mp4").write_bytes(b"fake-bai10")
    (cache / "bai1.mp4").write_bytes(b"fake-cache-bai1")
    monkeypatch.delenv("PYTEST_CURRENT_TEST", raising=False)

    res = cli._find_matching_transcript_or_video(
        video_name="bai1.mp4",
        lesson="Bai 1",
        file_hash=None,
        duration=60.0,
        force=True,
        url=None,
    )
    assert res.sentences == [], "Không được khớp nhầm bai10.mp4 hoặc quét file media từ cache/"

    # Kiểm tra dọn dẹp temp_url_audio sau khi bóc băng xong
    monkeypatch.setattr(cli, "is_safe_remote_url", lambda u: True)
    created_temp_files = []

    def fake_ffmpeg_run(cmd, **kwargs):
        out_path = Path(cmd[-1])
        out_path.write_bytes(b"fake-mp3-stream")
        created_temp_files.append(out_path)
        return SimpleNamespace(returncode=0)

    monkeypatch.setattr(subprocess, "run", fake_ffmpeg_run)

    import backend.ai.groq_service as groq_mod
    import backend.ai.transcript_refiner as refiner_mod

    monkeypatch.setattr(
        groq_mod,
        "transcribe_with_groq",
        lambda path, **kw: TranscriptOutput(
            video="bai1.mp4",
            duration=10.0,
            sentences=[Sentence(id="S0001", start=0.0, end=10.0, text="Xin chào các bạn.")],
        ),
    )

    class FakeRefiner:
        def __init__(self, **kw):
            pass

        def refine_transcript(self, t, **kw):
            return t

    monkeypatch.setattr(refiner_mod, "TranscriptRefiner", FakeRefiner)

    res_url = cli._find_matching_transcript_or_video(
        video_name="bai1.mp4",
        lesson="Bai 1",
        file_hash=None,
        duration=10.0,
        force=True,
        url="https://pub.example.com/bai1.mp4",
    )
    assert len(res_url.sentences) == 1
    assert len(created_temp_files) == 1
    assert not created_temp_files[0].exists(), "Tệp audio_url tạm tải từ URL phải được dọn sạch sau khi bóc băng"


def test_whisper_transcriber_checks_sha256_cache_before_groq_and_respects_outline_flag(tmp_path, monkeypatch):
    from backend.ai.models import Sentence, TranscriptOutput
    from backend.ai.whisper_service import WhisperTranscriber, compute_file_sha256
    import backend.ai.groq_service as groq_mod
    import backend.ai.whisper_service as whisper_mod

    media = tmp_path / "lesson.mp4"
    media.write_bytes(b"fake-video-content-for-cache-test")
    file_hash = compute_file_sha256(str(media))

    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    cached_payload = TranscriptOutput(
        video="lesson.mp4",
        duration=12.0,
        sentences=[Sentence(id="S0001", start=0.0, end=12.0, text="Nội dung từ cache.")],
    )
    (cache_dir / f"{file_hash}_transcript.json").write_text(
        cached_payload.model_dump_json(), encoding="utf-8"
    )

    monkeypatch.setattr(whisper_mod.default_ai_config, "whisper_api_key", "gsk_fake_key")
    groq_calls = []

    def fake_groq(media_path, **kwargs):
        groq_calls.append(kwargs)
        return TranscriptOutput(
            video="lesson.mp4",
            duration=12.0,
            sentences=[Sentence(id="S0001", start=0.0, end=12.0, text="Nội dung từ Groq.")],
        )

    monkeypatch.setattr(groq_mod, "transcribe_with_groq", fake_groq)

    tr = WhisperTranscriber(cache_dir=str(cache_dir))
    # 1. Cache HIT -> KHÔNG được gọi Groq API
    res_cached = tr.transcribe(str(media), outline_text="Python: list, dict", force_recompute=False)
    assert res_cached.sentences[0].text == "Nội dung từ cache."
    assert groq_calls == [], "Khi SHA-256 cache HIT thì không được gọi Groq API"

    # 2. force_recompute=True -> gọi Groq, truyền outline_text, và cập nhật cache
    monkeypatch.setattr(whisper_mod.default_ai_config, "use_outline_as_prompt", True)
    res_forced = tr.transcribe(str(media), outline_text="Python: list, dict", force_recompute=True)
    assert res_forced.sentences[0].text == "Nội dung từ Groq."
    assert len(groq_calls) == 1
    assert groq_calls[0].get("outline_text") == "Python: list, dict"
    saved_cache = json.loads((cache_dir / f"{file_hash}_transcript.json").read_text(encoding="utf-8"))
    assert saved_cache["sentences"][0]["text"] == "Nội dung từ Groq."


def test_groq_service_uses_config_prompt_hallucination_clean_and_ffmpeg_fallback(tmp_path, monkeypatch):
    import shutil
    import urllib.request
    import backend.ai.groq_service as groq_mod

    audio = tmp_path / "sample.mp3"
    audio.write_bytes(b"ID3fake-mp3-data")

    # 1. _resolve_ffmpeg_exe fallback sang imageio_ffmpeg khi PATH không có ffmpeg
    monkeypatch.setattr(shutil, "which", lambda name: None)
    ffmpeg_bin = groq_mod._resolve_ffmpeg_exe()
    assert ffmpeg_bin and Path(ffmpeg_bin).exists()

    # 2. call_groq_whisper_api dùng URL từ default_ai_config.whisper_api_url
    captured_req = {}

    class FakeResp:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def read(self):
            return json.dumps({
                "duration": 10.0,
                "segments": [
                    {"start": 0.0, "end": 5.0, "text": "Xin chào 습니다 kênh kênh kênh kênh javascript"},
                ],
            }).encode("utf-8")

    def fake_urlopen(req, timeout=120):
        captured_req["url"] = req.full_url
        captured_req["body"] = req.data.read() if hasattr(req.data, "read") else req.data
        return FakeResp()

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setattr(
        groq_mod.default_ai_config,
        "whisper_api_url",
        "https://custom-whisper.example.com/v1/audio/transcriptions",
    )
    monkeypatch.setattr(groq_mod.default_ai_config, "whisper_language", "en")
    monkeypatch.setattr(groq_mod.default_ai_config, "use_outline_as_prompt", True)
    monkeypatch.setattr(groq_mod, "CACHE_DIR", tmp_path / "cache")
    monkeypatch.setattr(groq_mod, "TRANSCRIPTS_DIR", tmp_path / "transcripts")
    monkeypatch.setattr(groq_mod, "extract_audio_mp3", lambda src, dst: False)
    monkeypatch.setattr(groq_mod, "get_video_duration_seconds", lambda p: 10.0)

    out = groq_mod.transcribe_with_groq(
        str(audio),
        api_key="gsk_test_key",
        save_to_transcripts=False,
        outline_text="FastAPI: Pydantic, Uvicorn",
    )
    assert captured_req["url"] == "https://custom-whisper.example.com/v1/audio/transcriptions"
    assert b'name="language"\r\n\r\nen' in captured_req["body"]
    assert b'name="prompt"' in captured_req["body"]
    assert b"Pydantic" in captured_req["body"]
    # Kiểm tra output đã được làm sạch ảo giác Hàn Quốc, lặp từ 'kênh' và chuẩn hóa JavaScript
    assert "습니다" not in out.sentences[0].text
    assert "kênh kênh kênh" not in out.sentences[0].text
    assert "JavaScript" in out.sentences[0].text
