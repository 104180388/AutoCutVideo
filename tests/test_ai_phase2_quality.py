"""Phase 2 TDD Tests: Smart Groq chunking + overlap dedup, domain-aware initial prompt, Refiner guardrails & boundary context."""

import json
import sys
from pathlib import Path
from types import SimpleNamespace
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


def test_groq_long_video_chunks_directly_at_high_bitrate_with_overlap_dedup(tmp_path, monkeypatch):
    """Video dài > 20 phút phải cắt chunk trực tiếp ở 48kbps kèm overlap 5s và khử trùng lặp biên."""
    import subprocess
    import backend.ai.groq_service as groq_mod

    long_video = tmp_path / "long_lecture.mp4"
    long_video.write_bytes(b"fake-long-mp4")

    monkeypatch.setattr(groq_mod, "CACHE_DIR", tmp_path / "cache")
    monkeypatch.setattr(groq_mod, "TRANSCRIPTS_DIR", tmp_path / "transcripts")
    monkeypatch.setattr(groq_mod, "get_video_duration_seconds", lambda p: 2500.0)

    extract_all_called = False

    def fail_if_extract_whole(*args, **kwargs):
        nonlocal extract_all_called
        extract_all_called = True
        raise AssertionError("Video dài > 20 phút phải cắt chunk trực tiếp, không nén cả video xuống 16kbps trước!")

    monkeypatch.setattr(groq_mod, "extract_audio_mp3", fail_if_extract_whole)

    ffmpeg_cmds = []

    def fake_subprocess_run(cmd, **kwargs):
        ffmpeg_cmds.append(cmd)
        out_file = Path(cmd[-1])
        out_file.parent.mkdir(parents=True, exist_ok=True)
        out_file.write_bytes(b"ID3fakechunk")
        return SimpleNamespace(returncode=0)

    monkeypatch.setattr(subprocess, "run", fake_subprocess_run)

    # 3 chunks cho video 2500s (0..1200, 1195..2400, 2395..2500)
    chunk_responses = [
        {
            "duration": 1200.0,
            "segments": [
                {"start": 0.0, "end": 10.0, "text": "Mở đầu bài giảng JavaScript."},
                {"start": 1196.0, "end": 1199.5, "text": "Tiếp theo chúng ta tìm hiểu về vòng lặp for."},
            ],
        },
        {
            "duration": 1205.0,
            "segments": [
                # Trùng với câu cuối chunk 1 ở vùng overlap (1195 + 1.1 = 1196.1 -> 1199.6)
                {"start": 1.1, "end": 4.6, "text": "Tiếp theo chúng ta tìm hiểu về vòng lặp for."},
                {"start": 5.5, "end": 12.0, "text": "Cú pháp vòng lặp gồm ba phần chính."},
                {"start": 1201.0, "end": 1204.5, "text": "Bây giờ sang bài tập thực hành cuối cùng."},
            ],
        },
        {
            "duration": 105.0,
            "segments": [
                # Trùng với câu cuối chunk 2 ở vùng overlap (2395 + 1.0 = 2396.0 -> 2399.5)
                {"start": 1.0, "end": 4.5, "text": "Bây giờ sang bài tập thực hành cuối cùng."},
                {"start": 6.0, "end": 15.0, "text": "Cảm ơn các bạn đã theo dõi bài học."},
            ],
        },
    ]
    call_idx = {"i": 0}

    def fake_call_groq(audio_path, api_key, model="whisper-large-v3", language="vi", prompt=None, **kw):
        idx = call_idx["i"]
        call_idx["i"] += 1
        assert prompt is not None and "JavaScript" in prompt
        return chunk_responses[idx]

    monkeypatch.setattr(groq_mod, "call_groq_whisper_api", fake_call_groq)

    out = groq_mod.transcribe_with_groq(
        str(long_video),
        api_key="gsk_test_key",
        save_to_transcripts=False,
        outline_text="JavaScript: vòng lặp for",
    )

    assert extract_all_called is False
    assert len(ffmpeg_cmds) == 3
    # Kiểm tra chất lượng bitrate 48k và không dùng -c copy từ video gốc
    assert "-b:a" in ffmpeg_cmds[0] and "48k" in ffmpeg_cmds[0]
    # Kiểm tra chunk 2 bắt đầu lùi lại 5s overlap (1195.0)
    ss_idx = ffmpeg_cmds[1].index("-ss")
    assert float(ffmpeg_cmds[1][ss_idx + 1]) == pytest.approx(1195.0, abs=0.1)

    texts = [s.text for s in out.sentences]
    assert len(texts) == 5, f"Phải khử 2 câu trùng lặp vùng overlap, còn 5 câu duy nhất; thực tế: {texts}"
    assert texts.count("Tiếp theo chúng ta tìm hiểu về vòng lặp for.") == 1
    assert texts.count("Bây giờ sang bài tập thực hành cuối cùng.") == 1
    # Mốc thời gian phải tăng dần không chồng lấn
    for prev_s, next_s in zip(out.sentences, out.sentences[1:]):
        assert prev_s.start <= next_s.start
        assert prev_s.end <= next_s.start + 0.01


def test_prompt_builder_avoids_web3_bias_for_general_programming_lectures():
    """Bài giảng lập trình thông thường không được bị bơm từ khóa Web3/Blockchain gây nhận diện nhầm."""
    from backend.ai.prompt_builder import build_initial_prompt

    py_prompt = build_initial_prompt("Lý thuyết: biến, hàm, vòng lặp for, dictionary")
    assert "Bài giảng lập trình:" in py_prompt
    assert "dictionary" in py_prompt
    for web3_term in ("DefiLlama", "Superteam", "OpenGov", "Solana", "airdrop", "Polkadot"):
        assert web3_term not in py_prompt, f"Không được bơm thuật ngữ Web3 '{web3_term}' vào bài giảng Python"

    # Khi đề cương có từ khóa Web3/Blockchain thì tự động bổ sung từ điển Web3
    web3_prompt = build_initial_prompt("Giới thiệu Blockchain, Smart Contract và hệ sinh thái Solana")
    assert "Blockchain" in web3_prompt
    assert "Solana" in web3_prompt
    assert any(t in web3_prompt for t in ("Web3", "on-chain", "DApp", "Solidity"))


def test_refiner_passes_previous_batch_context_and_rejects_summarization_or_overlap():
    """Refiner truyền ngữ cảnh biên cho lô sau và từ chối lô nếu LLM tự tóm tắt mất >45% nội dung hoặc trả ID chồng lấn."""
    from backend.ai.models import Sentence, TranscriptOutput
    from backend.ai.transcript_refiner import TranscriptRefiner

    # 1. Kiểm tra ngữ cảnh biên giữa lô 1 và lô 2 (chia lô nhỏ max_items=20 với Groq)
    sentences = [
        Sentence(
            id=f"S{i:04d}",
            start=float((i - 1) * 3),
            end=float(i * 3),
            text=f"Đây là câu bài giảng số {i} giải thích chi tiết khái niệm lập trình cơ bản trong khóa học.",
        )
        for i in range(1, 25)
    ]
    transcript = TranscriptOutput(video="ctx.mp4", duration=72.0, sentences=sentences)

    captured_prompts = []

    def fake_generate(prompt: str, **kw):
        captured_prompts.append(prompt)
        if "S0001" in prompt and "INPUT:" in prompt:
            # Lô 1 (S0001..S0020): giả lập LLM tóm tắt quá ngắn (chỉ còn 1 câu 15 ký tự -> vi phạm anti-summarization!)
            return SimpleNamespace(
                text=json.dumps({
                    "sentences": [
                        {"start_id": "S0001", "end_id": "S0020", "text": "Tóm tắt ngắn."}
                    ]
                })
            )
        # Lô 2 (S0021..S0024): giả lập LLM trả bình thường hợp lệ
        return SimpleNamespace(
            text=json.dumps({
                "sentences": [
                    {
                        "start_id": f"S{i:04d}",
                        "end_id": f"S{i:04d}",
                        "text": f"Đây là câu bài giảng số {i} giải thích chi tiết khái niệm lập trình cơ bản trong khóa học.",
                    }
                    for i in range(21, 25)
                ]
            })
        )

    refiner = object.__new__(TranscriptRefiner)
    refiner.models_to_try = ["openai/gpt-oss-20b"]
    refiner.refine_models_to_try = ["openai/gpt-oss-20b"]
    refiner._default_models_to_try = ("openai/gpt-oss-20b",)
    refiner.model_name = "openai/gpt-oss-20b"
    refiner.exhausted_models = set()
    refiner._unavailable_models = set()
    refiner._generate_with_fallback = fake_generate

    result = TranscriptRefiner.refine_transcript(refiner, transcript, max_workers=1)

    assert len(captured_prompts) == 2
    # Lô 1 không có ngữ cảnh liền trước; lô 2 phải có ngữ cảnh từ câu cuối lô 1 (S0020)
    assert "NGỮ CẢNH LIỀN TRƯỚC" not in captured_prompts[0]
    assert "NGỮ CẢNH LIỀN TRƯỚC" in captured_prompts[1]
    assert "câu bài giảng số 20" in captured_prompts[1]

    # Lô 1 bị LLM tóm tắt mất >90% nội dung -> guardrail phải reject và fallback giữ đủ 20 câu gốc!
    assert len(result.sentences) == 24, (
        f"Guardrail chống tóm tắt phải giữ nguyên 20 câu lô 1 + 4 câu lô 2 = 24 câu, thực tế: {len(result.sentences)}"
    )
    assert "Tóm tắt ngắn." not in [s.text for s in result.sentences]


def test_refiner_rejects_overlapping_or_out_of_order_ids_without_duplicating_sentences():
    """Nếu LLM trả về start_id..end_id chồng lấn hoặc ngược thứ tự, Refiner không được nhân bản câu hoặc lệch thứ tự."""
    from backend.ai.models import Sentence, TranscriptOutput
    from backend.ai.transcript_refiner import TranscriptRefiner

    sentences = [
        Sentence(id="S0001", start=0.0, end=4.0, text="Câu một giới thiệu về biến trong Python."),
        Sentence(id="S0002", start=4.0, end=8.0, text="Câu hai giới thiệu về kiểu dữ liệu số nguyên."),
        Sentence(id="S0003", start=8.0, end=12.0, text="Câu ba giải thích cách ép kiểu dữ liệu."),
        Sentence(id="S0004", start=12.0, end=16.0, text="Câu bốn tổng kết phần kiến thức vừa học."),
    ]
    transcript = TranscriptOutput(video="overlap.mp4", duration=16.0, sentences=sentences)

    # LLM trả S0001..S0002, sau đó lại chồng S0002..S0003, và trả ngược S0004..S0003
    bad_resp = SimpleNamespace(
        text=json.dumps({
            "sentences": [
                {"start_id": "S0001", "end_id": "S0002", "text": "Câu một giới thiệu về biến trong Python. Câu hai giới thiệu về kiểu dữ liệu số nguyên."},
                {"start_id": "S0002", "end_id": "S0003", "text": "Câu hai bị lặp lại. Câu ba giải thích cách ép kiểu dữ liệu."},
                {"start_id": "S0004", "end_id": "S0003", "text": "Đoạn ngược thứ tự không hợp lệ."},
            ]
        })
    )

    refiner = object.__new__(TranscriptRefiner)
    refiner.models_to_try = ["gemini-3.5-flash-lite"]
    refiner.model_name = "gemini-3.5-flash-lite"
    refiner.exhausted_models = set()
    refiner._generate_with_fallback = lambda *a, **kw: bad_resp

    result = TranscriptRefiner.refine_transcript(refiner, transcript)
    texts = [s.text for s in result.sentences]
    assert "Câu hai bị lặp lại." not in texts
    assert "Đoạn ngược thứ tự không hợp lệ." not in texts
    # Phải giữ đủ 4 câu hợp lệ theo thứ tự tăng dần
    assert len(result.sentences) == 4
    for prev_s, next_s in zip(result.sentences, result.sentences[1:]):
        assert prev_s.start <= next_s.start
