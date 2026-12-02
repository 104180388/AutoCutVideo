"""Module hiệu đính, tách câu đơn & phân đoạn ngữ nghĩa bài giảng bằng LLM (Google Gemini chính, Groq Qwen dự phòng cuối).

Nhiệm vụ trong Pipeline:
1. Tiếp nhận kết quả bóc băng từ Whisper (đã có mốc thời gian start, end).
2. Dùng Google Gemini LLM (dự phòng cuối Groq Qwen khi Gemini hết quota) sửa lỗi chính tả tiếng Việt, chuẩn hóa thuật ngữ chuyên ngành và tách các đoạn dài thành từng câu đơn.
3. Nội suy mốc thời gian [start, end] tương ứng cho từng câu đơn và đánh lại mã định danh tuần tự S0001, S0002...
4. Dùng SEGMENT_LLM tùy chọn (nếu cấu hình) → Google Gemini → Groq Qwen dự phòng cuối chia bài giảng thành các chương/chủ đề (SegmentsDTO) phục vụ Backend Spring Boot & Frontend Studio.
"""

from concurrent.futures import ThreadPoolExecutor, as_completed
from contextlib import nullcontext
import gc
import json
import logging
import os
from pathlib import Path
import re
import sys
import threading
import time
from types import SimpleNamespace
import unicodedata
from typing import Optional, List, Dict, Any, Set
import urllib.error
import urllib.request

from google import genai
from google.genai import types

from .models import LLMOutput, Sentence, TranscriptOutput
from .prompt_builder import extract_terms_from_outline
from .config_loader import (
    atomic_write_text,
    classify_ai_api_error,
    default_ai_config,
    log_ai_api_error,
    resolve_work_dir,
    summarize_error,
)
from .post_processor import (
    ensure_sentence_casing_and_punctuation,
    split_segment_into_timed_sentences,
)
from .whisper_service import format_duration, build_progress_bar
from .progress import emit_progress

logger = logging.getLogger("AutoCut.AI.Refiner")
PROJECT_ROOT = resolve_work_dir()

DEFAULT_GROQ_FALLBACK_MODEL = "qwen/qwen3.8-27b"
DEFAULT_GROQ_EXTRA_MODEL = DEFAULT_GROQ_FALLBACK_MODEL
DEFAULT_GROQ_API_URL = "https://api.groq.com/openai/v1/chat/completions"

GROQ_FALLBACK_MODELS = [
    DEFAULT_GROQ_FALLBACK_MODEL,
]

GEMINI_FALLBACK_MODELS = [
    "gemini-3.5-flash-lite",
    "gemini-3.8-flash",
    "gemini-3.6-flash",
    "gemini-3.5-flash",
    "gemini-flash-latest",
    "gemini-pro-latest",
]

FALLBACK_MODELS = [
    *GEMINI_FALLBACK_MODELS,
    *GROQ_FALLBACK_MODELS,
]

# Timeout 60s cho bước phân đoạn dài, 120s cho Segmenter suy luận sâu tùy chọn, 20s cho các lô chau chuốt nhỏ
REFINER_HTTP_TIMEOUT_MS = 60000.0
CUSTOM_SEGMENT_HTTP_TIMEOUT_MS = 120000.0
REFINE_BATCH_HTTP_TIMEOUT_MS = 20000.0
DEFAULT_REFINE_MAX_WORKERS = 2
EXHAUSTED_MODEL_COOLDOWN_SEC = 60.0

# Model trả 504/timeout bị đánh dấu "chết" và bỏ qua trong 30 phút.
# Mỗi lần phân tích là một tiến trình Python mới, nên trạng thái phải lưu ra đĩa,
# nếu không lần chạy sau lại chờ đủ 58s cho từng model đã chết.
DEAD_MODEL_COOLDOWN_SEC = float(os.environ.get("GEMINI_DEAD_COOLDOWN_SEC", "1800"))
MODEL_HEALTH_FILE = PROJECT_ROOT / "cache" / "gemini_model_health.json"
_health_lock = threading.Lock()


def _load_model_health() -> Dict[str, Any]:
    try:
        if MODEL_HEALTH_FILE.is_file():
            data = json.loads(MODEL_HEALTH_FILE.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                return data
    except Exception as exc:  # noqa: BLE001 - hỏng file thì coi như chưa có
        logger.debug(f"[GEMINI-HEALTH] Không đọc được {MODEL_HEALTH_FILE.name}: {exc}")
    return {}


def _save_model_health(data: Dict[str, Any]) -> None:
    try:
        MODEL_HEALTH_FILE.parent.mkdir(parents=True, exist_ok=True)
        tmp = MODEL_HEALTH_FILE.with_name(MODEL_HEALTH_FILE.name + ".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(MODEL_HEALTH_FILE)
    except Exception as exc:  # noqa: BLE001 - lỗi ghi không được làm hỏng pipeline
        logger.debug(f"[GEMINI-HEALTH] Không ghi được {MODEL_HEALTH_FILE.name}: {exc}")


def _mark_model_dead(model_name: str) -> None:
    """Ghi nhận model vừa 504/timeout để các lần chạy sau bỏ qua."""
    with _health_lock:
        data = _load_model_health()
        dead = data.get("dead")
        if not isinstance(dead, dict):
            dead = {}
        dead[model_name] = time.time()
        data["dead"] = dead
        _save_model_health(data)


def _mark_model_healthy(model_name: str) -> None:
    """Lưu model vừa chạy được để lần sau ưu tiên gọi trước."""
    with _health_lock:
        data = _load_model_health()
        data["preferred"] = model_name
        dead = data.get("dead")
        if isinstance(dead, dict):
            dead.pop(model_name, None)
            data["dead"] = dead
        _save_model_health(data)


def _is_model_dead(model_name: str) -> bool:
    dead = _load_model_health().get("dead")
    if not isinstance(dead, dict):
        return False
    marked_at = dead.get(model_name)
    if not isinstance(marked_at, (int, float)):
        return False
    return (time.time() - marked_at) < DEAD_MODEL_COOLDOWN_SEC


def _preferred_model() -> Optional[str]:
    preferred = _load_model_health().get("preferred")
    if isinstance(preferred, str) and preferred and not _is_model_dead(preferred):
        return preferred
    return None


def _is_dead_model_error(err: Exception) -> bool:
    """504 DEADLINE_EXCEEDED / timeout: model coi như không dùng được trong phiên này."""
    text = str(err).lower()
    return (
        "504" in text
        or "deadline" in text
        or "timed out" in text
        or "timeout" in text
    )


def _is_groq_model(model_name: str) -> bool:
    """Nhận diện model chạy qua Groq Cloud (không phải họ Google Gemini)."""
    return bool(model_name) and not model_name.strip().lower().startswith("gemini")


def _provider_label(model_name: str) -> str:
    return "GROQ" if _is_groq_model(model_name) else "GEMINI"


def slugify_vi(text: str) -> str:
    """Chuyển chuỗi tiếng Việt sang slug ASCII chuẩn (ví dụ: 'Kiểu dữ liệu & Biến' -> 'kieu-du-lieu-bien')."""
    if not text:
        return "chu-de"
    s = text.replace("đ", "d").replace("Đ", "D")
    s = unicodedata.normalize("NFD", s)
    s = "".join(ch for ch in s if unicodedata.category(ch) != "Mn")
    s = re.sub(r"[^a-zA-Z0-9]+", "-", s).strip("-").lower()
    return s[:48].strip("-") or "chu-de"


_DANGLING_CONNECTOR_EXACT = frozenset({
    "thì", "và", "là", "hoặc", "nhưng", "nhưng mà", "mà", "nên", "nên là",
    "cho nên", "cho nên là", "tức là", "nghĩa là", "ví dụ", "ví dụ như",
    "đầu tiên là", "tiếp theo là", "bây giờ là", "tại vì", "tại vì là",
    "bởi vì", "khi mà", "nếu mà", "còn", "còn về", "về phần",
})
_DANGLING_TRAILING_WORDS = frozenset({
    "là", "mà", "thì", "và", "hoặc", "như", "về", "của", "cho", "với", "để", "nếu", "khi",
})


def _is_dangling_connector(text: str) -> bool:
    """Nhận diện câu nối/mở ý còn bỏ lửng (ví dụ: 'Thì.', 'Mình sẽ tới cái phần là.') không nên đứng cuối phân đoạn."""
    norm = re.sub(r"[.?!,…:;]+$", "", (text or "").strip()).strip().lower()
    norm = re.sub(r"\s+", " ", norm)
    if not norm:
        return False
    if norm in _DANGLING_CONNECTOR_EXACT:
        return True
    words = norm.split(" ")
    return len(words) <= 6 and words[-1] in _DANGLING_TRAILING_WORDS


def _strip_reasoning_and_fences(raw_text: str) -> str:
    """Loại bỏ khối suy luận <think>...</think> và markdown fence quanh JSON."""
    cleaned = re.sub(r"<think>.*?</think>", "", raw_text, flags=re.IGNORECASE | re.DOTALL).strip()
    fence_match = re.search(r"```(?:json)?\s*(.*?)\s*```", cleaned, flags=re.IGNORECASE | re.DOTALL)
    if fence_match:
        cleaned = fence_match.group(1).strip()
    return cleaned


def _parse_json_response(
    response: Any,
    model_name: str,
    warn_on_truncation: bool = True,
) -> Dict[str, Any]:
    """Kiểm tra giới hạn token đầu ra, bóc khối reasoning/markdown và parse JSON từ phản hồi LLM."""
    provider = _provider_label(model_name)
    candidates = getattr(response, "candidates", None)
    if warn_on_truncation and candidates:
        finish_reason = str(getattr(candidates[0], "finish_reason", "") or "").upper()
        if "MAX_TOKENS" in finish_reason or finish_reason == "LENGTH":
            logger.warning(f"[{provider}-TOKEN_OR_QUOTA_EXHAUSTED] {model_name}: cham MAX_TOKENS, JSON co the bi cat")
    raw_text = str(getattr(response, "text", "") or "").strip()
    cleaned = _strip_reasoning_and_fences(raw_text)
    try:
        parsed = json.loads(cleaned)
    except json.JSONDecodeError:
        start_idx = cleaned.find("{")
        end_idx = cleaned.rfind("}")
        if start_idx == -1 or end_idx <= start_idx:
            raise
        parsed = json.loads(cleaned[start_idx : end_idx + 1])
    if isinstance(parsed, list) and parsed and all(isinstance(it, dict) for it in parsed):
        first = parsed[0]
        if len(parsed) == 1 and any(k in first for k in ("sentences", "sections", "items")):
            return first
        if "topics" in first or "label" in first:
            return {"sections": parsed}
        if any(k in first for k in ("start_id", "id", "text")):
            return {"sentences": parsed}
    if not isinstance(parsed, dict):
        raise ValueError(f"LLM {model_name} khong tra ve JSON object")
    return parsed


def _extract_usage_tokens(response: Any) -> tuple[int, int, int]:
    """Trích (prompt_tokens, completion_tokens, total_tokens) từ phản hồi Groq hoặc Gemini."""
    usage = getattr(response, "usage", None)
    if isinstance(usage, dict):
        p_tok = int(usage.get("prompt_tokens") or 0)
        c_tok = int(usage.get("completion_tokens") or 0)
        t_tok = int(usage.get("total_tokens") or (p_tok + c_tok))
        return p_tok, c_tok, t_tok
    if usage is not None:
        p_tok = int(getattr(usage, "prompt_tokens", 0) or 0)
        c_tok = int(getattr(usage, "completion_tokens", 0) or 0)
        t_tok = int(getattr(usage, "total_tokens", 0) or (p_tok + c_tok))
        return p_tok, c_tok, t_tok

    meta = getattr(response, "usage_metadata", None)
    if meta is not None:
        p_tok = int(getattr(meta, "prompt_token_count", 0) or 0)
        c_tok = int(getattr(meta, "candidates_token_count", 0) or 0)
        t_tok = int(getattr(meta, "total_token_count", 0) or (p_tok + c_tok))
        return p_tok, c_tok, t_tok
    return 0, 0, 0


def _validate_llm_sections(parsed: Dict[str, Any]) -> LLMOutput:
    """Xác thực cấu trúc sections/topics trả về từ LLM bằng Pydantic LLMOutput."""
    raw_sections = parsed.get("sections")
    if not isinstance(raw_sections, list) or not raw_sections:
        raise ValueError("AI không trả về danh sách sections hợp lệ.")
    normalized_sections: List[Dict[str, Any]] = []
    for sec_idx, sec in enumerate(raw_sections, start=1):
        if not isinstance(sec, dict):
            raise ValueError(f"Section #{sec_idx} không phải JSON object.")
        raw_topics = sec.get("topics")
        if not isinstance(raw_topics, list):
            raise ValueError(f"Section #{sec_idx} có trường topics không phải danh sách.")
        norm_topics: List[Dict[str, Any]] = []
        for top in raw_topics:
            if not isinstance(top, dict):
                raise ValueError("Mục topic không phải JSON object.")
            title = str(top.get("title") or "").strip()
            slug = str(top.get("slug") or "").strip() or (slugify_vi(title) if title else "")
            norm_topics.append({
                "title": title,
                "slug": slug,
                "start_id": str(top.get("start_id") or "").strip(),
                "end_id": str(top.get("end_id") or "").strip(),
            })
        normalized_sections.append({
            "label": str(sec.get("label") or f"Phần {sec_idx}").strip(),
            "topics": norm_topics,
        })
    validated = LLMOutput.model_validate({"sections": normalized_sections})
    if not any(sec.topics for sec in validated.sections):
        raise ValueError("AI trả về danh sách sections/topics rỗng.")
    return validated


def _build_timeline_anchors(sentences: List[Sentence], total_duration: float) -> str:
    """Sinh 1 dòng neo thời gian siêu gọn (mỗi ~5 phút) để LLM ước lượng độ dài chủ đề mà không cần gắn timestamp từng câu."""
    if total_duration < 120.0 or len(sentences) < 6:
        return ""
    step_sec = max(180.0, total_duration / 18.0)
    anchors: List[str] = [f"{sentences[0].id}={format_duration(sentences[0].start)}"]
    next_mark = step_sec
    last_id = sentences[0].id
    for s in sentences[1:-1]:
        if s.start >= next_mark:
            anchors.append(f"{s.id}={format_duration(s.start)}")
            last_id = s.id
            next_mark = s.start + step_sec
    if sentences[-1].id != last_id:
        anchors.append(f"{sentences[-1].id}={format_duration(sentences[-1].end)}")
    return "MỐC THỜI GIAN THAM CHIẾU: " + " | ".join(anchors)


def _is_model_not_found_error(err: Exception) -> bool:
    """Nhận diện lỗi 404 NOT_FOUND (model không tồn tại trên endpoint/API key hiện tại)."""
    return bool(re.search(r"(?<![\w.])404(?![\w.])|not_found|not found", str(err).lower()))


class TranscriptRefiner:
    """Bộ hiệu đính, tách câu đơn và phân đoạn chủ đề (Google Gemini chính, SEGMENT_LLM tùy chọn cho phân đoạn, Groq Qwen dự phòng cuối)."""

    def __init__(
        self,
        api_key: Optional[str] = None,
        model_name: Optional[str] = None,
        exhausted_models: Optional[Set[str]] = None,
        unavailable_models: Optional[Set[str]] = None,
        groq_api_key: Optional[str] = None,
        groq_api_url: Optional[str] = None,
        refine_model: Optional[str] = None,
        segment_model: Optional[str] = None,
        segment_llm_api_key: Optional[str] = None,
        segment_llm_api_url: Optional[str] = None,
        segment_llm_model: Optional[str] = None,
    ):
        self.groq_api_key = (
            groq_api_key
            if groq_api_key is not None
            else getattr(default_ai_config, "groq_api_key", "")
        )
        self.groq_api_url = (
            groq_api_url
            or getattr(default_ai_config, "groq_api_url", DEFAULT_GROQ_API_URL)
        )
        self.api_key = api_key if api_key is not None else default_ai_config.gemini_api_key
        self.segment_llm_api_key = (
            segment_llm_api_key
            if segment_llm_api_key is not None
            else getattr(default_ai_config, "segment_llm_api_key", "")
        )
        self.segment_llm_api_url = (
            segment_llm_api_url
            if segment_llm_api_url is not None
            else getattr(default_ai_config, "segment_llm_api_url", "")
        )
        self.segment_llm_model = (
            segment_llm_model
            if segment_llm_model is not None
            else getattr(default_ai_config, "segment_llm_model", "")
        )
        has_custom_segment_llm = bool(
            self.segment_llm_api_key and self.segment_llm_api_url and self.segment_llm_model
        )

        if not self.groq_api_key and not self.api_key and not has_custom_segment_llm:
            logger.error("[GEMINI-API_KEY_ERROR] Thieu GROQ_API_KEY va GEMINI_API_KEY trong .env")
            raise ValueError("Không tìm thấy GROQ_API_KEY hoặc GEMINI_API_KEY trong .env hoặc cấu hình!")

        groq_fallback = getattr(default_ai_config, "groq_fallback_model", DEFAULT_GROQ_FALLBACK_MODEL) or DEFAULT_GROQ_FALLBACK_MODEL
        gemini_primary = getattr(default_ai_config, "gemini_model", "gemini-3.5-flash-lite")

        gemini_models: List[str] = []
        skipped_gemini: List[str] = []
        if self.api_key:
            ordered_gemini = list(dict.fromkeys([gemini_primary, *GEMINI_FALLBACK_MODELS]))
            remembered = _preferred_model()
            if remembered and remembered in ordered_gemini:
                ordered_gemini = [remembered] + [m for m in ordered_gemini if m != remembered]
            # Bỏ các model Gemini đã chết trong 30 phút qua, nhưng luôn giữ ít nhất một ứng viên
            alive_gemini = [m for m in ordered_gemini if not _is_model_dead(m)]
            gemini_models = alive_gemini or ordered_gemini
            skipped_gemini = [m for m in ordered_gemini if m not in gemini_models]

        refine_order: List[str] = []
        segment_order: List[str] = []
        if model_name:
            refine_order.append(model_name)
            segment_order.append(model_name)
        if refine_model:
            refine_order.append(refine_model)
        if has_custom_segment_llm:
            segment_order.append(self.segment_llm_model)
        if segment_model:
            segment_order.append(segment_model)
        refine_order.extend(gemini_models)
        segment_order.extend(gemini_models)
        if self.groq_api_key and groq_fallback:
            refine_order.append(groq_fallback)
            segment_order.append(groq_fallback)

        self.refine_models_to_try = list(dict.fromkeys(refine_order))
        self.segment_models_to_try = list(dict.fromkeys(segment_order))
        self.models_to_try = list(self.refine_models_to_try or self.segment_models_to_try)
        self._default_models_to_try = tuple(self.models_to_try)
        self.model_name = self.models_to_try[0]
        if skipped_gemini:
            logger.info(f"[GEMINI-HEALTH] Bỏ qua model lỗi gần đây: {', '.join(skipped_gemini)}")
        self.exhausted_models: Set[str] = exhausted_models if exhausted_models is not None else set()
        self._unavailable_models: Set[str] = unavailable_models if unavailable_models is not None else set()
        self._exhausted_at: Dict[str, float] = {}
        self._lock = threading.Lock()
        self.client = (
            genai.Client(
                api_key=self.api_key,
                http_options={"timeout": REFINER_HTTP_TIMEOUT_MS},
            )
            if self.api_key
            else None
        )

    def _is_custom_segment_model(self, model_candidate: str) -> bool:
        return bool(
            model_candidate
            and getattr(self, "segment_llm_api_key", "")
            and getattr(self, "segment_llm_api_url", "")
            and model_candidate == getattr(self, "segment_llm_model", "")
        )

    def _provider_for_model(self, model_candidate: str) -> str:
        if self._is_custom_segment_model(model_candidate):
            return "SEGMENT_LLM"
        return _provider_label(model_candidate)

    def _call_groq(
        self,
        model_candidate: str,
        prompt: str,
        timeout_sec: Optional[float] = None,
        api_key_override: Optional[str] = None,
        api_url_override: Optional[str] = None,
        use_json_mode: bool = True,
    ):
        """Gọi Chat Completions chuẩn OpenAI (Groq Cloud hoặc endpoint Segmenter tùy chọn) bằng stdlib urllib."""
        api_key = api_key_override if api_key_override is not None else getattr(self, "groq_api_key", "")
        if not api_key:
            raise RuntimeError("401 Unauthorized: missing GROQ_API_KEY")

        api_url = api_url_override or getattr(self, "groq_api_url", DEFAULT_GROQ_API_URL)
        req_timeout_sec = float(timeout_sec) if timeout_sec is not None else (REFINER_HTTP_TIMEOUT_MS / 1000.0)
        headers = {
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
            "User-Agent": (
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
            ),
        }

        def send_request(include_response_format: bool) -> Dict[str, Any]:
            payload: Dict[str, Any] = {
                "model": model_candidate,
                "messages": [{"role": "user", "content": prompt}],
                "temperature": 0.1,
            }
            if "gpt-oss" in model_candidate.lower():
                payload["reasoning_effort"] = "low"
            if include_response_format:
                payload["response_format"] = {"type": "json_object"}
            req = urllib.request.Request(
                api_url,
                data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                headers=headers,
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=req_timeout_sec) as resp:
                return json.loads(resp.read().decode("utf-8"))

        def read_err_body(http_err: urllib.error.HTTPError) -> str:
            try:
                return http_err.read().decode("utf-8", errors="ignore")
            except Exception:
                return ""

        try:
            data = send_request(include_response_format=use_json_mode)
        except urllib.error.HTTPError as err:
            body = read_err_body(err)
            body_lower = body.lower()
            retry_without_rf = use_json_mode and err.code == 400 and (
                "response_format" in body_lower
                or "json_object" in body_lower
                or "json_validate_failed" in body_lower
                or "failed to validate json" in body_lower
            )
            if retry_without_rf:
                try:
                    data = send_request(include_response_format=False)
                except urllib.error.HTTPError as retry_err:
                    retry_body = read_err_body(retry_err)
                    raise RuntimeError(
                        f"HTTP {retry_err.code} {retry_err.reason}: {retry_body[:500]}"
                    ) from retry_err
            else:
                raise RuntimeError(f"HTTP {err.code} {err.reason}: {body[:500]}") from err

        choices = data.get("choices") or []
        if not choices:
            raise ValueError("LLM khong tra ve choices hop le")
        choice0 = choices[0]
        message = choice0.get("message") or {}
        content = message.get("content")
        if isinstance(content, list):
            content = "".join(
                str(part.get("text", "")) if isinstance(part, dict) else str(part)
                for part in content
            )
        content_str = str(content or "").strip()
        if not content_str:
            raise ValueError("LLM tra ve noi dung rong")

        finish_reason = str(choice0.get("finish_reason") or "").lower()
        mapped_reason = "MAX_TOKENS" if finish_reason == "length" else finish_reason.upper()
        return SimpleNamespace(
            text=content_str,
            candidates=[SimpleNamespace(finish_reason=mapped_reason)],
            usage=data.get("usage"),
        )

    def _call_model(self, model_candidate: str, prompt: str, timeout_ms: Optional[float] = None):
        """Điều phối gọi Segmenter tùy chọn, Google Gemini SDK (chính) hoặc Groq Cloud (dự phòng cuối)."""
        effective_timeout_ms = float(timeout_ms) if timeout_ms is not None else REFINER_HTTP_TIMEOUT_MS
        if self._is_custom_segment_model(model_candidate):
            seg_timeout_sec = max(effective_timeout_ms, CUSTOM_SEGMENT_HTTP_TIMEOUT_MS) / 1000.0
            return self._call_groq(
                model_candidate,
                prompt,
                timeout_sec=seg_timeout_sec,
                api_key_override=self.segment_llm_api_key,
                api_url_override=self.segment_llm_api_url,
                use_json_mode=False,
            )
        if _is_groq_model(model_candidate):
            return self._call_groq(model_candidate, prompt, timeout_sec=effective_timeout_ms / 1000.0)
        client = getattr(self, "client", None)
        if client is None:
            raise RuntimeError("401 Unauthorized: missing GEMINI_API_KEY")
        return client.models.generate_content(
            model=model_candidate,
            contents=prompt,
            config=types.GenerateContentConfig(
                response_mime_type="application/json",
                temperature=0.1,
                http_options=types.HttpOptions(timeout=effective_timeout_ms),
            ),
        )

    def _evict_cooled_down_models_locked(self, exhausted: Set[str], exhausted_at: Dict[str, float]) -> None:
        """Gỡ các model từng báo 429/503/504 nếu đã qua cửa sổ hồi (60s)."""
        now = time.monotonic()
        expired = [
            m for m, marked_at in list(exhausted_at.items())
            if (now - marked_at) >= EXHAUSTED_MODEL_COOLDOWN_SEC
        ]
        for m in expired:
            exhausted.discard(m)
            exhausted_at.pop(m, None)

    def _record_usage_locked(self, model_candidate: str, response: Any, is_fallback: bool) -> None:
        metrics = getattr(self, "_metrics", None)
        if metrics is None:
            metrics = {
                "calls": 0,
                "prompt_tokens": 0,
                "completion_tokens": 0,
                "total_tokens": 0,
                "fallback_count": 0,
                "models_used": [],
            }
            self._metrics = metrics
        p_tok, c_tok, t_tok = _extract_usage_tokens(response)
        metrics["calls"] += 1
        metrics["prompt_tokens"] += p_tok
        metrics["completion_tokens"] += c_tok
        metrics["total_tokens"] += t_tok
        if is_fallback:
            metrics["fallback_count"] += 1
        if model_candidate and model_candidate not in metrics["models_used"]:
            metrics["models_used"].append(model_candidate)

    def get_metrics_summary(self) -> Dict[str, Any]:
        """Trả về bản tóm tắt lượt gọi LLM, model đã dùng và số token tiêu thụ trong phiên."""
        lock = getattr(self, "_lock", None) or nullcontext()
        with lock:
            metrics = getattr(self, "_metrics", None) or {}
            return {
                "calls": int(metrics.get("calls", 0)),
                "prompt_tokens": int(metrics.get("prompt_tokens", 0)),
                "completion_tokens": int(metrics.get("completion_tokens", 0)),
                "total_tokens": int(metrics.get("total_tokens", 0)),
                "fallback_count": int(metrics.get("fallback_count", 0)),
                "models_used": list(metrics.get("models_used", [])),
            }

    def _try_candidate_models(
        self,
        candidates: List[str],
        prompt: str,
        lock: Any,
        exhausted: Set[str],
        exhausted_at: Dict[str, float],
        unavailable: Set[str],
        timeout_ms: Optional[float] = None,
    ):
        """Thử lần lượt danh sách model ứng viên (Google Gemini chính -> Groq Qwen dự phòng cuối)."""
        last_err = None
        had_non_quota_err = False
        for idx, model_candidate in enumerate(candidates):
            with lock:
                if model_candidate in unavailable:
                    continue
            provider = self._provider_for_model(model_candidate)
            for attempt in range(1, 3):
                try:
                    response = self._call_model(model_candidate, prompt, timeout_ms=timeout_ms)
                    # Xác thực phản hồi parse được JSON trước khi chấp nhận (không in lặp cảnh báo MAX_TOKENS)
                    _parse_json_response(response, model_candidate, warn_on_truncation=False)
                    with lock:
                        self.model_name = model_candidate
                        exhausted.discard(model_candidate)
                        exhausted_at.pop(model_candidate, None)
                        self._record_usage_locked(model_candidate, response, is_fallback=(idx > 0))
                    if provider == "GEMINI":
                        _mark_model_healthy(model_candidate)
                    logger.info(f"[{provider}] Model: {model_candidate}")
                    return response, None, had_non_quota_err
                except Exception as err:
                    last_err = err
                    err_str = str(err)
                    err_lower = err_str.lower()
                    code, _ = classify_ai_api_error(err)
                    is_key_err = code == "API_KEY_ERROR"
                    has_other_provider = any(
                        self._provider_for_model(other) != provider for other in candidates[idx + 1 :]
                    )
                    log_ai_api_error(
                        logger,
                        provider,
                        model_candidate,
                        err,
                        is_fatal=is_key_err and not has_other_provider,
                    )
                    if is_key_err:
                        if has_other_provider:
                            with lock:
                                for other in candidates:
                                    if self._provider_for_model(other) == provider:
                                        unavailable.add(other)
                            break
                        raise err
                    if _is_model_not_found_error(err):
                        with lock:
                            unavailable.add(model_candidate)
                        break
                    if _is_dead_model_error(err):
                        had_non_quota_err = True
                        # 504/timeout trên Gemini: ghi ra đĩa để lần chạy sau không chờ lại 60s
                        if provider == "GEMINI":
                            _mark_model_dead(model_candidate)
                        with lock:
                            exhausted.add(model_candidate)
                            exhausted_at[model_candidate] = time.monotonic()
                        break
                    if code == "TOKEN_OR_QUOTA_EXHAUSTED":
                        with lock:
                            exhausted.add(model_candidate)
                            exhausted_at[model_candidate] = time.monotonic()
                        break
                    had_non_quota_err = True
                    is_overload_or_timeout = (
                        "503" in err_str
                        or "504" in err_str
                        or "UNAVAILABLE" in err_str
                        or "DEADLINE_EXCEEDED" in err_str
                        or "timed out" in err_lower
                        or "timeout" in err_lower
                    )
                    has_more_candidates = any(
                        other not in unavailable for other in candidates[idx + 1 :]
                    )
                    if ("503" in err_str or "UNAVAILABLE" in err_str) and attempt < 2 and not has_more_candidates:
                        time.sleep(2)
                        continue
                    if is_overload_or_timeout:
                        with lock:
                            exhausted.add(model_candidate)
                            exhausted_at[model_candidate] = time.monotonic()
                    break
        return None, last_err, had_non_quota_err

    def _generate_with_fallback(
        self,
        prompt: str,
        models_override: Optional[List[str]] = None,
        timeout_ms: Optional[float] = None,
    ):
        """Gọi LLM API (Google Gemini chính, Groq Qwen dự phòng cuối): bỏ qua 404 suốt phiên, tạm cooldown 60s cho 429/413/503/504."""
        lock = getattr(self, "_lock", None) or nullcontext()
        with lock:
            exhausted = getattr(self, "exhausted_models", None)
            if exhausted is None:
                exhausted = set()
                self.exhausted_models = exhausted
            unavailable = getattr(self, "_unavailable_models", None)
            if unavailable is None:
                unavailable = set()
                self._unavailable_models = unavailable
            exhausted_at = getattr(self, "_exhausted_at", None)
            if exhausted_at is None:
                exhausted_at = {}
                self._exhausted_at = exhausted_at

            self._evict_cooled_down_models_locked(exhausted, exhausted_at)

            model_list = models_override if models_override is not None else self.models_to_try
            available_models = [m for m in model_list if m not in unavailable]
            candidates = [m for m in available_models if m not in exhausted]
            skipped_exhausted = [m for m in available_models if m in exhausted]
            if not candidates and available_models:
                exhausted.clear()
                exhausted_at.clear()
                candidates = list(available_models)
                skipped_exhausted = []

        if not candidates:
            raise RuntimeError("Không có model LLM khả dụng trong danh sách fallback.")

        response, last_err, had_non_quota_err = self._try_candidate_models(
            candidates, prompt, lock, exhausted, exhausted_at, unavailable, timeout_ms=timeout_ms
        )
        if response is not None:
            return response

        # Nếu các model chưa hết quota đều chết vì 503/504 (không phải 429/404),
        # thử cứu vớt bằng các model từng 429 trước đó thay vì kẹt chết ở 1 model 503.
        tried_models = list(candidates)
        if had_non_quota_err and skipped_exhausted:
            recovery_resp, recovery_err, _ = self._try_candidate_models(
                skipped_exhausted, prompt, lock, exhausted, exhausted_at, unavailable, timeout_ms=timeout_ms
            )
            if recovery_resp is not None:
                return recovery_resp
            tried_models.extend(skipped_exhausted)
            if recovery_err is not None:
                last_err = recovery_err

        if last_err is not None:
            target_label = tried_models[0] if len(tried_models) == 1 else ",".join(tried_models)
            provider_label = self._provider_for_model(tried_models[-1]) if tried_models else "GEMINI"
            log_ai_api_error(logger, provider_label, target_label, last_err, is_fatal=True)
        # pyrefly: ignore[bad-raise]
        raise last_err

    @staticmethod
    def _build_char_batches(sentences: List[Sentence], max_chars: int = 4000, max_items: int = 15) -> List[List[Sentence]]:
        """Gom các câu thành từng lô dựa theo tổng số ký tự để tối ưu số lượt gọi API Gemini, giữ kích thước vừa phải để tinh chỉnh chi tiết từng câu."""
        batches: List[List[Sentence]] = []
        current_batch: List[Sentence] = []
        current_chars = 0

        for s in sentences:
            s_len = len(s.text)
            if current_batch and (current_chars + s_len > max_chars or len(current_batch) >= max_items):
                batches.append(current_batch)
                current_batch = [s]
                current_chars = s_len
            else:
                current_batch.append(s)
                current_chars += s_len

        if current_batch:
            batches.append(current_batch)
        return batches

    @staticmethod
    def _interpolate_sentences(start: float, end: float, sentence_texts: List[str]) -> List[dict]:
        """Phân bổ mốc thời gian [start, end] cho danh sách các câu đã tách theo tỷ lệ độ dài ký tự."""
        clean_list = [
            ensure_sentence_casing_and_punctuation(t)
            for t in sentence_texts
            if t and t.strip()
        ]
        if not clean_list:
            return []

        if len(clean_list) == 1:
            return [{
                "start": round(float(start), 2),
                "end": round(float(end), 2),
                "text": clean_list[0]
            }]

        total_dur = max(0.01, float(end) - float(start))
        lengths = [max(1, len(s)) for s in clean_list]
        total_len = sum(lengths)

        timed_items: List[dict] = []
        curr_start = float(start)
        for idx, (s_text, c_len) in enumerate(zip(clean_list, lengths)):
            if idx == len(clean_list) - 1:
                curr_end = round(float(end), 2)
            else:
                curr_end = round(curr_start + total_dur * (c_len / total_len), 2)
                if curr_end <= curr_start:
                    curr_end = round(curr_start + 0.05, 2)

            timed_items.append({
                "start": round(curr_start, 2),
                "end": curr_end,
                "text": s_text
            })
            curr_start = curr_end

        return timed_items

    @staticmethod
    def _fallback_batch_items(batch: List[Sentence]) -> List[dict]:
        items: List[dict] = []
        for orig_s in batch:
            items.extend(split_segment_into_timed_sentences(orig_s.start, orig_s.end, orig_s.text))
        return items

    def _generate_for_task(self, prompt: str, task: str):
        """Gọi LLM theo danh sách ưu tiên và timeout riêng cho từng phần việc ('refine' 20s, 'segment' 60s)."""
        current_models = getattr(self, "models_to_try", None)
        default_models = getattr(self, "_default_models_to_try", None)
        if default_models is not None and current_models is not None and tuple(current_models) == default_models:
            task_models = getattr(self, f"{task}_models_to_try", None)
            task_timeout = REFINE_BATCH_HTTP_TIMEOUT_MS if task == "refine" else REFINER_HTTP_TIMEOUT_MS
            return self._generate_with_fallback(
                prompt,
                models_override=task_models if task_models and task_models != current_models else None,
                timeout_ms=task_timeout,
            )
        return self._generate_with_fallback(prompt)

    def _all_models_exhausted(self, model_list: Optional[List[str]] = None) -> bool:
        lock = getattr(self, "_lock", None) or nullcontext()
        with lock:
            try_models = model_list if model_list is not None else (getattr(self, "models_to_try", None) or [])
            ex_models = getattr(self, "exhausted_models", None) or set()
            unavail_models = getattr(self, "_unavailable_models", None) or set()
            unique_models = set(try_models)
            return bool(unique_models) and len(unique_models & (ex_models | unavail_models)) >= len(unique_models)

    def _wait_for_cooldown_if_all_exhausted(
        self,
        model_list: Optional[List[str]],
        abort_event: threading.Event,
    ) -> tuple[bool, bool]:
        """Kiểm tra model khả dụng; nếu tất cả đang cooldown thì chờ model hồi sớm nhất. Trả về (can_proceed, did_wait)."""
        if abort_event.is_set():
            return False, False

        lock = getattr(self, "_lock", None) or nullcontext()
        with lock:
            try_models = model_list if model_list is not None else (getattr(self, "models_to_try", None) or [])
            if not try_models:
                return True, False
            ex_models = getattr(self, "exhausted_models", None)
            ex_at = getattr(self, "_exhausted_at", None)
            unavail_models = getattr(self, "_unavailable_models", None) or set()

            if ex_models is not None and ex_at is not None:
                self._evict_cooled_down_models_locked(ex_models, ex_at)

            available = [m for m in try_models if m not in unavail_models]
            if not available:
                return False, False
            if ex_models is None or any(m not in ex_models for m in available):
                return True, False
            if not ex_at or getattr(self, "_cooldown_wait_failures", 0) >= 3:
                return False, False

            now = time.monotonic()
            remaining = [
                max(0.0, EXHAUSTED_MODEL_COOLDOWN_SEC - (now - ex_at[m]))
                for m in available
                if m in ex_at
            ]
            if not remaining:
                return False, False
            wait_sec = min(remaining) + 0.2

        logger.info(f"[REFINER] Tat ca model dang cooldown, cho {wait_sec:.1f}s de hoi quota...")
        if abort_event.wait(wait_sec):
            return False, True

        with lock:
            if ex_models is not None and ex_at is not None:
                self._evict_cooled_down_models_locked(ex_models, ex_at)
                if all(m in ex_models for m in available):
                    earliest = min((m for m in available if m in ex_at), key=lambda m: ex_at[m], default=None)
                    if earliest is not None:
                        ex_models.discard(earliest)
                        ex_at.pop(earliest, None)
        return True, True

    def _refine_single_batch(
        self,
        b_idx: int,
        batch: List[Sentence],
        terms_hint: str,
        abort_event: threading.Event,
        prev_context: Optional[List[Sentence]] = None,
    ) -> List[dict]:
        """Hiệu đính 1 lô câu bằng LLM; chờ cooldown nếu toàn bộ model tạm hết quota, fallback cục bộ khi lỗi kéo dài."""
        refine_models = getattr(self, "refine_models_to_try", None)
        can_proceed, waited = self._wait_for_cooldown_if_all_exhausted(refine_models, abort_event)
        if not can_proceed:
            return self._fallback_batch_items(batch)

        batch_data = [{"id": s.id, "text": s.text} for s in batch]
        terms_line = f"\n- {terms_hint}" if terms_hint else ""
        context_block = ""
        if prev_context:
            ctx_text = " ".join(s.text.strip() for s in prev_context[-2:] if s.text and s.text.strip())
            if ctx_text:
                context_block = (
                    f"\nNGỮ CẢNH LIỀN TRƯỚC (chỉ tham khảo mạch câu, KHÔNG xuất lại): {ctx_text[:280]}"
                )
        compact_input = json.dumps(batch_data, ensure_ascii=False, separators=(",", ":"))
        prompt = (
            "Biên tập bản bóc băng bài giảng tiếng Việt sau và trả về DUY NHẤT JSON:\n"
            f'{{"sentences":[{{"start_id":"{batch[0].id}","end_id":"{batch[0].id}","text":"..."}}]}}\n'
            "Quy tắc:\n"
            "- Giữ riêng từng câu đơn hoàn chỉnh (start_id=end_id); CHỈ gộp các mẩu bị vỡ câu lửng lơ do lấy hơi.\n"
            "- Giữ nguyên văn 100% từ ngữ, từ đệm, số liệu, thuật ngữ; KHÔNG tóm tắt hay viết lại văn phong.\n"
            "- Chỉ sửa lỗi chính tả nghe nhầm, chuẩn hóa viết hoa tên riêng/thuật ngữ và thêm dấu kết câu (. ? !)."
            f"{terms_line}\n"
            f"- Bao phủ liên tục mọi id từ {batch[0].id} đến {batch[-1].id}, không bỏ sót."
            f"{context_block}\n"
            f"INPUT:{compact_input}"
        )
        lock = getattr(self, "_lock", None) or nullcontext()
        parsed = None
        for attempt in range(2):
            if attempt > 0:
                can_proceed, did_wait = self._wait_for_cooldown_if_all_exhausted(refine_models, abort_event)
                waited = waited or did_wait
                if not can_proceed:
                    return self._fallback_batch_items(batch)
            try:
                response = self._generate_for_task(prompt, "refine")
                parsed = _parse_json_response(response, getattr(self, "model_name", "unknown"))
                response = None  # chuỗi JSON lớn, giải phóng ngay sau khi parse
                with lock:
                    self._cooldown_wait_failures = 0
                break
            except Exception as e:
                code = log_ai_api_error(
                    logger,
                    f"REFINER lo {b_idx}",
                    getattr(self, "model_name", "unknown"),
                    e,
                    is_fatal=False,
                )
                if code == "API_KEY_ERROR":
                    abort_event.set()
                    return self._fallback_batch_items(batch)
                if attempt == 0 and not waited and self._all_models_exhausted(refine_models):
                    continue
                if waited and self._all_models_exhausted(refine_models):
                    with lock:
                        self._cooldown_wait_failures = getattr(self, "_cooldown_wait_failures", 0) + 1
                return self._fallback_batch_items(batch)

        if not isinstance(parsed, dict):
            return self._fallback_batch_items(batch)

        batch_map = {s.id: s for s in batch}
        batch_idx_map = {s.id: i for i, s in enumerate(batch)}
        merged_sentences = parsed.get("sentences") or parsed.get("items") or []

        extracted_batch_items: List[dict] = []
        covered_ids = set()
        last_covered_idx = -1

        if isinstance(merged_sentences, list) and merged_sentences:
            for it in merged_sentences:
                if not isinstance(it, dict):
                    continue
                start_id = it.get("start_id") or it.get("id")
                end_id = it.get("end_id") or start_id
                txt = str(it.get("text") or "").strip()

                # Định dạng tương thích nếu Gemini trả về mảng con sentences
                if not txt and "sentences" in it and isinstance(it["sentences"], list):
                    multi_sents = [str(x).strip() for x in it["sentences"] if str(x).strip()]
                    if start_id in batch_map:
                        s_pos = batch_idx_map[start_id]
                        if s_pos <= last_covered_idx:
                            continue
                        orig_s = batch_map[start_id]
                        extracted_batch_items.extend(
                            self._interpolate_sentences(orig_s.start, orig_s.end, multi_sents)
                        )
                        covered_ids.add(start_id)
                        last_covered_idx = s_pos
                    continue

                if not txt:
                    continue

                s_obj = batch_map.get(start_id)
                e_obj = batch_map.get(end_id)
                if s_obj is not None and e_obj is not None:
                    s_pos = batch_idx_map[start_id]
                    e_pos = batch_idx_map[end_id]
                    # Chặn khoảng ID ngược thứ tự hoặc chồng lấn lên câu đã xử lý
                    if e_pos < s_pos or s_pos <= last_covered_idx:
                        continue
                    s_start = s_obj.start
                    s_end = e_obj.end
                    if s_end <= s_start:
                        s_end = round(s_start + 1.0, 2)
                    split_items = split_segment_into_timed_sentences(s_start, s_end, txt)
                    if split_items:
                        extracted_batch_items.extend(split_items)
                    else:
                        extracted_batch_items.append({
                            "start": round(float(s_start), 2),
                            "end": round(float(s_end), 2),
                            "text": ensure_sentence_casing_and_punctuation(txt)
                        })
                    for pos in range(s_pos, e_pos + 1):
                        covered_ids.add(batch[pos].id)
                    last_covered_idx = e_pos

        # Guardrail chống tóm tắt / bịa lời: từ chối lô nếu độ dài thay đổi quá lệch so với bản gốc
        orig_covered_chars = sum(len(s.text.strip()) for s in batch if s.id in covered_ids)
        out_chars = sum(len(str(it.get("text") or "").strip()) for it in extracted_batch_items)
        if orig_covered_chars >= 60 and (
            out_chars < orig_covered_chars * 0.55 or out_chars > orig_covered_chars * 1.85
        ):
            logger.warning(
                f"[REFINER lo {b_idx}] Tu choi ket qua do lech do dai bat thuong "
                f"({out_chars}/{orig_covered_chars} ky tu) -> fallback cuc bo"
            )
            return self._fallback_batch_items(batch)

        # Nếu LLM xử lý tốt và bao phủ ít nhất 70% số mẩu trong batch
        if extracted_batch_items and len(covered_ids) >= max(1, int(len(batch) * 0.7)):
            missing_batch = [s for s in batch if s.id not in covered_ids]
            if missing_batch:
                for ms in missing_batch:
                    extracted_batch_items.append({
                        "start": round(float(ms.start), 2),
                        "end": round(float(ms.end), 2),
                        "text": ensure_sentence_casing_and_punctuation(ms.text)
                    })
                extracted_batch_items.sort(key=lambda x: x["start"])
            return extracted_batch_items
        return self._fallback_batch_items(batch)

    def refine_transcript(
        self,
        transcript: TranscriptOutput,
        outline_text: Optional[str] = None,
        start_from_id: Optional[str] = None,
        max_workers: Optional[int] = None
    ) -> TranscriptOutput:
        """Hiệu đính chính tả và tách từng câu đơn trên toàn bộ transcript, sau đó đánh lại mã S0001, S0002..."""
        if not transcript.sentences:
            return transcript

        if getattr(self, "_lock", None) is None:
            self._lock = threading.Lock()

        terms = extract_terms_from_outline(outline_text) if outline_text else []
        terms_hint = f"Thuật ngữ bài giảng cần đối chiếu: {', '.join(terms)}" if terms else ""

        prefix_items: List[dict] = []
        target_sentences: List[Sentence] = []
        resuming = bool(start_from_id)

        for s in transcript.sentences:
            if resuming and s.id != start_from_id:
                prefix_items.extend(split_segment_into_timed_sentences(s.start, s.end, s.text))
            else:
                resuming = False
                target_sentences.append(s)

        active_models = getattr(self, "refine_models_to_try", None) or getattr(self, "models_to_try", None) or []
        using_groq = bool(active_models) and _is_groq_model(active_models[0])
        if using_groq:
            # Groq Free giới hạn ~8.000 TPM/model -> chia lô gọn & chạy tuần tự để tránh 429/413
            batch_max_items = 20
            batch_max_chars = 4000
            effective_workers = max_workers if max_workers is not None else 1
        else:
            batch_max_items = 60 if len(target_sentences) > 200 else 25
            batch_max_chars = 12000 if len(target_sentences) > 200 else 6000
            effective_workers = max_workers if max_workers is not None else DEFAULT_REFINE_MAX_WORKERS

        batches = self._build_char_batches(target_sentences, max_chars=batch_max_chars, max_items=batch_max_items)
        total_batches = len(batches)
        refine_start_wall = time.perf_counter()
        abort_event = threading.Event()
        self._cooldown_wait_failures = 0
        batch_results: List[Optional[List[dict]]] = [None] * total_batches

        def write_progress(completed: int, label_batch: List[Sentence], b_num: int):
            elapsed_ref = time.perf_counter() - refine_start_wall
            percent_ref = (completed / total_batches) * 100.0 if total_batches > 0 else 100.0
            mapped_pct = 43.0 + (percent_ref / 100.0) * 28.0
            emit_progress(
                mapped_pct,
                "refine",
                f"Đang hiệu đính & tách câu (lô {b_num}/{total_batches}, {label_batch[0].id}–{label_batch[-1].id})...",
                current=max(1, completed if completed > 0 else b_num),
                total=total_batches,
            )
            if completed > 0:
                avg_per_batch = elapsed_ref / completed
                eta_ref = avg_per_batch * (total_batches - completed)
                eta_str = f"~{format_duration(eta_ref)}"
            else:
                eta_str = "đang tính..."
            bar = build_progress_bar(percent_ref)
            sys.stdout.write(
                f"\r[AI Refiner] [{bar}] {percent_ref:5.1f}% | "
                f"Lô {b_num}/{total_batches} ({label_batch[0].id}->{label_batch[-1].id}) | "
                f"Đã chạy: {format_duration(elapsed_ref)} | Còn lại (ETA): {eta_str}   "
            )
            sys.stdout.flush()

        if total_batches > 0:
            emit_progress(
                43.0,
                "refine",
                f"Bắt đầu hiệu đính chính tả & tách câu ({total_batches} lô)...",
                current=0,
                total=total_batches,
            )

        workers = max(1, min(int(effective_workers or 1), total_batches)) if total_batches > 0 else 1
        if workers <= 1:
            for idx, batch in enumerate(batches):
                write_progress(idx, batch, idx + 1)
                prev_ctx = batches[idx - 1][-2:] if (idx > 0 and len(batches[idx - 1]) >= 2) else None
                batch_results[idx] = self._refine_single_batch(
                    idx + 1, batch, terms_hint, abort_event, prev_context=prev_ctx
                )
                done_pct = 43.0 + ((idx + 1) / total_batches) * 28.0
                emit_progress(
                    done_pct,
                    "refine",
                    f"Đã hiệu đính xong lô {idx + 1}/{total_batches}.",
                    current=idx + 1,
                    total=total_batches,
                )
        else:
            completed_count = 0
            with ThreadPoolExecutor(max_workers=workers) as executor:
                future_to_idx = {
                    executor.submit(
                        self._refine_single_batch,
                        idx + 1,
                        batch,
                        terms_hint,
                        abort_event,
                        batches[idx - 1][-2:] if (idx > 0 and len(batches[idx - 1]) >= 2) else None,
                    ): idx
                    for idx, batch in enumerate(batches)
                }
                for future in as_completed(future_to_idx):
                    idx = future_to_idx[future]
                    batch_results[idx] = future.result()
                    completed_count += 1
                    write_progress(completed_count, batches[idx], idx + 1)

        refined_items: List[dict] = list(prefix_items)
        for items in batch_results:
            if items:
                refined_items.extend(items)

        if total_batches > 0:
            total_ref_elapsed = time.perf_counter() - refine_start_wall
            bar = build_progress_bar(100.0)
            sys.stdout.write(
                f"\r[Gemini Refiner] [{bar}] 100.0% | "
                f"Đã xử lý {total_batches}/{total_batches} lô | "
                f"Hoàn tất trong: {format_duration(total_ref_elapsed)}                        \n"
            )
            sys.stdout.flush()
            emit_progress(
                72.0,
                "refine",
                f"Hoàn tất hiệu đính {total_batches}/{total_batches} lô ({len(refined_items)} câu thoại).",
                current=total_batches,
                total=total_batches,
            )

        digit_count = 5 if len(refined_items) > 9999 else 4
        new_sentences: List[Sentence] = []
        for idx, item in enumerate(refined_items, start=1):
            new_sentences.append(
                Sentence(
                    id=f"S{idx:0{digit_count}d}",
                    start=item["start"],
                    end=item["end"],
                    text=item["text"]
                )
            )

        transcript.sentences = new_sentences
        # Giải phóng danh sách câu tạm khi transcript lớn (mỗi câu là object Pydantic)
        if len(new_sentences) > 200:
            gc.collect()
        return transcript

    @staticmethod
    def _build_segment_prompt(
        video_name: str,
        lesson_name: str,
        window_sentences: List[Sentence],
        formatted_lines: List[str],
        window_duration: float,
        section_labels: List[str],
        max_part_duration: float,
        drop_labels: Optional[List[str]] = None,
        outline_text: Optional[str] = None,
    ) -> str:
        first_id = window_sentences[0].id
        last_id = window_sentences[-1].id
        section_labels_str = ", ".join(f'"{lbl}"' for lbl in section_labels)

        drop_hint = ""
        if drop_labels:
            drop_str = ", ".join(f'"{lbl}"' for lbl in drop_labels)
            drop_hint = f" Nếu có đoạn lạc đề/nghỉ giải lao rõ rệt, gán nhãn thuộc {drop_str}."

        outline_block = ""
        if outline_text and outline_text.strip():
            outline_block = f"\nĐỀ CƯƠNG THAM KHẢO:\n{outline_text.strip()[:1200]}\n"

        anchor_line = _build_timeline_anchors(window_sentences, window_duration)
        anchor_block = f"\n{anchor_line}\n" if anchor_line else ""

        if max_part_duration and max_part_duration > 0:
            max_sec = int(round(max_part_duration))
            max_min = round(max_part_duration / 60.0, 1)
            max_min_str = str(int(max_min)) if max_min.is_integer() else str(max_min)
            duration_rule = (
                f"7. QUY TẮC THỜI LƯỢNG (TỐI ĐA {max_min_str} PHÚT / {max_sec} GIÂY MỖI ĐOẠN VIDEO):\n"
                f"   Mỗi bài học / chủ đề (topic) KHÔNG ĐƯỢC dài quá {max_min_str} phút ({max_sec} giây). "
                f"Nếu một chủ đề kiến thức có nội dung dài hơn {max_min_str} phút, BẮT BUỘC phải chia chủ đề đó "
                "thành nhiều đoạn nhỏ nối tiếp nhau trong cùng section với tiêu đề kèm '(Phần 1)', '(Phần 2)' "
                f"(ví dụ: 'Khai báo biến (Phần 1)', 'Khai báo biến (Phần 2)'), sao cho mỗi đoạn đều <= {max_sec}s.\n"
                "   Khung độ dài mục tiêu: ưu tiên mỗi chủ đề khoảng 2–6 phút (hạn chế tách thành nhiều clip nhỏ dưới 90 giây, trừ phần Giới thiệu hoặc Tổng kết)."
            )
        else:
            duration_rule = (
                "7. QUY TẮC THỜI LƯỢNG (CẮT THEO ĐƠN VỊ KIẾN THỨC — KHÔNG cưỡng chế cắt cứng theo trần thời gian):\n"
                "   Hãy giữ trọn vẹn mỗi chủ đề kiến thức liền mạch thành một đoạn tự nhiên, chỉ tách khi thực sự chuyển ý/chủ đề mới.\n"
                "   Khung độ dài mục tiêu: ưu tiên mỗi chủ đề khoảng 2–6 phút (hạn chế tách thành nhiều clip nhỏ dưới 90 giây, trừ phần Giới thiệu hoặc Tổng kết)."
            )

        return f"""
Bạn là chuyên gia phân tích cấu trúc bài giảng video tự động (Semantic Video Segmentation).
Dưới đây là bản bóc băng (transcript) của video "{video_name}" (Chủ đề: "{lesson_name}", thời lượng: {window_duration}s), gồm các câu từ {first_id} đến {last_id}.
{outline_block}
NHIỆM VỤ:
1. Tự động nhận diện chủ đề và thể loại nội dung video (ví dụ: bài giảng lập trình, khóa học kiến thức, talkshow hỏi đáp, thuyết trình chuyên đề...).
2. Phân tích cấu trúc video thành các phần lớn (sections) phù hợp từ danh sách nhãn: {section_labels_str}. (Ví dụ: phần giải đáp câu hỏi khán giả/sinh viên dùng nhãn "Hỏi đáp").{drop_hint}
3. Trong mỗi phần lớn (section), BẮT BUỘC phân chia chi tiết thành các bài học / chủ đề cụ thể (topics) theo từng đơn vị kiến thức mà người nói giảng dạy (ví dụ đối với lập trình: thiết lập môi trường & lệnh đầu tiên, biến & kiểu dữ liệu, toán tử, rẽ nhánh if-else, vòng lặp for, object, function, array, string, DOM, bất đồng bộ, lưu trữ dữ liệu...). Tuyệt đối không được gộp bài giảng dài thành 1-2 đoạn chung chung.

QUY TẮC BẮT BUỘC:
1. Chủ đề (topic) đầu tiên của section đầu tiên PHẢI có "start_id": "{first_id}".
2. Chủ đề (topic) cuối cùng của section cuối cùng PHẢI có "end_id": "{last_id}".
3. Các topics phải nối tiếp nhau liên tục theo thứ tự thời gian tăng dần (end_id của topic trước liền kề với start_id của topic sau).
4. CẢNH BÁO QUAN TRỌNG VỀ MÃ CÂU: "start_id" và "end_id" BẮT BUỘC phải là mã câu ID thực tế có trong danh sách bên dưới (chỉ từ {first_id} đến {last_id}). TUYỆT ĐỐI KHÔNG lấy số giây thời gian (như 828s hay 1330s) để ghép thành mã câu giả!
5. RANH GIỚI CẮT SẠCH: Câu dẫn chuyển ý sang chủ đề hoặc câu hỏi mới (ví dụ: "Mình sẽ tới phần hỏi đáp...", "Rồi bên phía bạn X có câu hỏi...", "Bây giờ chúng ta sang...", "Cho nên là mình hy vọng...") PHẢI đặt làm "start_id" của chủ đề MỚI, KHÔNG để dính ở cuối chủ đề cũ. Tuyệt đối không chọn "end_id" là câu nối/mở ý còn bỏ lửng (như "Thì.", "Và.", "Là.", "Đầu tiên là.", "Cho nên là.").
6. "slug" phải là chuỗi không dấu, cách nhau bằng dấu gạch ngang (ví dụ: "bien-va-khoi-tao", "cau-truc-if-else").
{duration_rule}
8. Chỉ trả về JSON thuần túy theo đúng cấu trúc sections và topics sau (thay mọi placeholder <ID_...> bằng mã câu thật trong danh sách):

{{
  "sections": [
    {{
      "label": "Giới thiệu",
      "topics": [
        {{
          "title": "Tổng quan và mục lục bài giảng",
          "slug": "tong-quan-va-muc-luc",
          "start_id": "{first_id}",
          "end_id": "<ID_KET_THUC_1>"
        }}
      ]
    }},
    {{
      "label": "Lý thuyết",
      "topics": [
        {{
          "title": "Thiết lập môi trường & Lệnh đầu tiên",
          "slug": "moi-truong-va-lenh-dau-tien",
          "start_id": "<ID_BAT_DAU_2>",
          "end_id": "<ID_KET_THUC_2>"
        }},
        {{
          "title": "Khai báo và khởi tạo biến",
          "slug": "bien-va-khoi-tao",
          "start_id": "<ID_BAT_DAU_3>",
          "end_id": "<ID_KET_THUC_3>"
        }}
      ]
    }},
    {{
      "label": "Tổng kết",
      "topics": [
        {{
          "title": "Tổng kết và định hướng học tập",
          "slug": "tong-ket-bai-giang",
          "start_id": "<ID_BAT_DAU_CUOI>",
          "end_id": "{last_id}"
        }}
      ]
    }}
  ]
}}
{anchor_block}
DANH SÁCH CÂU TRANSCRIPT:
{chr(10).join(formatted_lines)}
"""

    def _call_segment_llm_with_retries(
        self,
        prompt: str,
        force_ai: bool,
        max_retries: Optional[int],
        write_llm_raw: bool = True,
    ) -> tuple[List[Dict[str, Any]], Optional[Dict[str, Any]]]:
        """Gọi LLM phân đoạn kèm retry, xác thực Pydantic LLMOutput và tùy chọn lưu cache/llm_raw.json."""
        attempt = 0
        while True:
            attempt += 1
            try:
                logger.info(f"[SEGMENTER] Goi AI lan #{attempt}")
                response = self._generate_for_task(prompt, "segment")
                parsed = _parse_json_response(response, getattr(self, "model_name", "unknown"))
                response = None  # chuỗi JSON lớn, giải phóng ngay sau khi parse

                used_model = getattr(self, "model_name", None) or (
                    self.models_to_try[0] if getattr(self, "models_to_try", None) else "unknown"
                )
                if isinstance(parsed, dict) and "sections" in parsed:
                    validated = _validate_llm_sections(parsed)
                    if write_llm_raw:
                        try:
                            llm_raw_path = PROJECT_ROOT / "cache" / "llm_raw.json"
                            llm_raw_payload = {"model": used_model, **parsed}
                            atomic_write_text(
                                llm_raw_path,
                                json.dumps(llm_raw_payload, ensure_ascii=False, indent=2),
                            )
                        except Exception as raw_err:
                            logger.warning(f"[SEGMENTER] Loi ghi llm_raw.json: {summarize_error(raw_err)}")

                    raw_topics: List[Dict[str, Any]] = []
                    for sec_idx, sec in enumerate(validated.sections, start=1):
                        sec_slug = slugify_vi(sec.label)
                        for top_idx, top in enumerate(sec.topics, start=1):
                            raw_topics.append({
                                "section_no": sec_idx,
                                "section": f"{sec_idx:02d}_{sec_slug}",
                                "topic_no": top_idx,
                                "topic": top.title,
                                "slug": top.slug or slugify_vi(top.title),
                                "start_id": top.start_id,
                                "end_id": top.end_id,
                            })
                    logger.info(f"[SEGMENTER] {used_model}: {len(validated.sections)} phan, {len(raw_topics)} muc (lan #{attempt})")
                    return raw_topics, parsed
                else:
                    candidate_segs = parsed.get("segments", []) if isinstance(parsed, dict) else []
                    if isinstance(candidate_segs, list) and len(candidate_segs) >= 2:
                        logger.info(f"[SEGMENTER] {used_model}: {len(candidate_segs)} phan doan (lan #{attempt})")
                        return candidate_segs, parsed
                    raise ValueError("AI không trả về cấu trúc sections hoặc segments hợp lệ.")

            except Exception as e:
                log_ai_api_error(logger, f"SEGMENTER #{attempt}", getattr(self, "model_name", "unknown"), e, is_fatal=False)
                if not force_ai:
                    logger.warning("[SEGMENTER] Fallback cuc bo (force_ai=False)")
                    return [], None
                if max_retries is not None and attempt >= max_retries:
                    logger.error(f"[SEGMENTER] That bai sau {attempt} lan: {summarize_error(e)}")
                    raise RuntimeError(f"Bắt buộc phân đoạn bằng AI nhưng AI gặp lỗi sau {attempt} lần thử: {e}")

                wait_sec = 0.05 if "pytest" in sys.modules else min(30, 2 + attempt * 2)
                err_str = str(e)
                if ("429" in err_str or "RESOURCE_EXHAUSTED" in err_str) and "pytest" not in sys.modules:
                    wait_sec = min(60, max(5, 5 * attempt))

                print(f"\n[AI Segmenter] Loi ({summarize_error(e)}). Doi {wait_sec}s thu lai lan {attempt + 1}...")
                time.sleep(wait_sec)

    @staticmethod
    def _split_sentence_windows(sentences: List[Sentence], max_window_chars: int) -> List[List[Sentence]]:
        """Chia transcript dài thành các cửa sổ câu liền kề nằm gọn trong giới hạn ký tự mà không cắt cụt lời thoại."""
        windows: List[List[Sentence]] = []
        current: List[Sentence] = []
        curr_chars = 0
        for s in sentences:
            line_len = len(s.id) + 2 + len(s.text) + 1
            if current and (curr_chars + line_len > max_window_chars):
                windows.append(current)
                current = [s]
                curr_chars = line_len
            else:
                current.append(s)
                curr_chars += line_len
        if current:
            windows.append(current)
        return windows

    def segment_transcript(
        self,
        transcript: TranscriptOutput,
        lesson_name: str,
        max_part_duration: float = 420.0,
        force_ai: bool = True,
        max_retries: Optional[int] = 2,
        outline_text: Optional[str] = None,
        enable_windowed: Optional[bool] = None,
    ) -> Dict[str, Any]:
        """Phân tích ngữ nghĩa danh sách câu S0001..Sxxxx và chia thành các phân đoạn chủ đề (SegmentsDTO).
        Bắt buộc phân đoạn bằng AI: nếu gặp lỗi sẽ kiên trì thử lại (retry loop) cho đến khi AI thành công.
        """
        sentences = transcript.sentences
        total_duration = round(float(transcript.duration or (sentences[-1].end if sentences else 180.0)), 2)

        if not sentences:
            return {
                "video": transcript.video,
                "lesson": lesson_name,
                "mode": "analyzed",
                "reviewed": False,
                "segments": []
            }

        sentence_map = {s.id: s for s in sentences}
        raw_topics: List[Dict[str, Any]] = []
        emit_progress(
            74.0,
            "segment",
            f"Đang phân tích ngữ nghĩa {len(sentences)} câu thoại để chia chủ đề...",
        )

        # Tự động chuyển force_ai = False nếu refiner là mock offline (không có models_to_try)
        if not getattr(self, "models_to_try", None):
            force_ai = False

        # Đọc toàn bộ câu transcript, tự động nén gọn hoặc chia cửa sổ nếu vượt max_llm_chars trong config.yaml (mặc định 60.000 ký tự)
        raw_cfg = getattr(default_ai_config, "raw_config", None) or {}
        seg_cfg = raw_cfg.get("segmentation", {}) or {}
        max_llm_chars = int(seg_cfg.get("max_llm_chars", 60000) or 60000)
        target_transcript_chars = max(8000, max_llm_chars - 3400)
        section_labels = seg_cfg.get("section_labels") or [
            "Giới thiệu", "Lý thuyết", "Thực hành ví dụ", "Bài tập", "Hỏi đáp", "Tổng kết"
        ]
        drop_labels = seg_cfg.get("drop_labels") or []
        effective_outline = outline_text if outline_text is not None else str((raw_cfg.get("outline") or {}).get("text") or "").strip()
        use_windowed = (
            bool(enable_windowed)
            if enable_windowed is not None
            else bool(seg_cfg.get("windowed_long_video", False))
        )

        # Bỏ timestamp khỏi prompt: bước phân đoạn chỉ cần mã câu + lời thoại,
        # mốc thời gian lấy lại từ Sentence.start/end nên không mất thông tin,
        # còn prompt ngắn hơn ~25% (ít token, ít RAM chuỗi).
        formatted_sentences = [
            f"{s.id}: {s.text}"
            for s in sentences
        ]
        total_formatted_chars = sum(len(line) + 1 for line in formatted_sentences)

        prompt: Optional[str] = None
        if use_windowed and total_formatted_chars > target_transcript_chars:
            # Chế độ chia cửa sổ cho video dài: giữ nguyên 100% lời thoại trong từng cửa sổ rồi ghép liền mạch
            win_budget = max(4000, int(target_transcript_chars * 0.72))
            windows = self._split_sentence_windows(sentences, max_window_chars=win_budget)
            merged_sections_raw: List[Dict[str, Any]] = []
            sec_counter = 0
            for w_idx, win_sents in enumerate(windows, start=1):
                win_start_pct = 74.0 + ((w_idx - 1) / max(1, len(windows))) * 14.0
                emit_progress(
                    win_start_pct,
                    "segment",
                    f"Đang phân đoạn chủ đề AI (cửa sổ {w_idx}/{len(windows)})...",
                    current=w_idx,
                    total=len(windows),
                )
                win_lines = [f"{s.id}: {s.text}" for s in win_sents]
                win_dur = round(max(1.0, win_sents[-1].end - win_sents[0].start), 2)
                win_prompt = self._build_segment_prompt(
                    video_name=transcript.video,
                    lesson_name=f"{lesson_name} (Cửa sổ {w_idx}/{len(windows)})",
                    window_sentences=win_sents,
                    formatted_lines=win_lines,
                    window_duration=win_dur,
                    section_labels=section_labels,
                    max_part_duration=max_part_duration,
                    drop_labels=drop_labels,
                    outline_text=effective_outline,
                )
                win_topics, win_parsed = self._call_segment_llm_with_retries(
                    win_prompt,
                    force_ai=force_ai,
                    max_retries=max_retries,
                    write_llm_raw=False,
                )
                if not win_topics:
                    raw_topics = []
                    break
                for wt in win_topics:
                    sec_counter += 1
                    wt_copy = dict(wt)
                    wt_copy["section_no"] = sec_counter
                    raw_topics.append(wt_copy)
                if isinstance(win_parsed, dict) and isinstance(win_parsed.get("sections"), list):
                    merged_sections_raw.extend(win_parsed["sections"])
            if raw_topics and merged_sections_raw:
                try:
                    used_model = getattr(self, "model_name", "unknown")
                    llm_raw_path = PROJECT_ROOT / "cache" / "llm_raw.json"
                    atomic_write_text(
                        llm_raw_path,
                        json.dumps({"model": used_model, "sections": merged_sections_raw}, ensure_ascii=False, indent=2),
                    )
                except Exception as raw_err:
                    logger.warning(f"[SEGMENTER] Loi ghi llm_raw.json: {summarize_error(raw_err)}")
        else:
            if total_formatted_chars > target_transcript_chars:
                # Bước 1: Rút gọn độ dài mỗi dòng, ưu tiên giữ đủ 100% mã câu S0001..Sxxxx
                fits_budget = False
                for char_cap in (140, 100, 75, 55):
                    compact_lines = []
                    for s in sentences:
                        t = s.text.strip()
                        if len(t) > char_cap:
                            t = t[: char_cap - 1].rstrip() + "…"
                        compact_lines.append(f"{s.id}: {t}")
                    formatted_sentences = compact_lines
                    if sum(len(line) + 1 for line in formatted_sentences) <= target_transcript_chars:
                        fits_budget = True
                        break

                # Bước 2 (video rất dài > 1.000 câu): chỉ gắn mốc giây mỗi 5 câu để nhường ngân sách cho nội dung lời thoại
                if not fits_budget:
                    last_idx = len(sentences) - 1
                    prefixes = [
                        f"{s.id} [{int(round(s.start))}s]: " if (i % 5 == 0 or i == last_idx) else f"{s.id}: "
                        for i, s in enumerate(sentences)
                    ]
                    prefix_total = sum(len(p) + 1 for p in prefixes)
                    dynamic_floor = max(12, (target_transcript_chars - prefix_total) // max(1, len(sentences)))
                    for char_cap in (100, 75, 55, 45, 38, 32, 26, 20, dynamic_floor):
                        sparse_lines = []
                        for pfx, s in zip(prefixes, sentences):
                            t = s.text.strip()
                            if len(t) > char_cap:
                                t = t[: max(1, char_cap - 1)].rstrip() + "…"
                            sparse_lines.append(f"{pfx}{t}")
                        formatted_sentences = sparse_lines
                        if sum(len(line) + 1 for line in formatted_sentences) <= target_transcript_chars:
                            break

            prompt = self._build_segment_prompt(
                video_name=transcript.video,
                lesson_name=lesson_name,
                window_sentences=sentences,
                formatted_lines=formatted_sentences,
                window_duration=total_duration,
                section_labels=section_labels,
                max_part_duration=max_part_duration,
                drop_labels=drop_labels,
                outline_text=effective_outline,
            )
            emit_progress(78.0, "segment", "Đang gọi AI LLM chia phân đoạn chủ đề & đặt tiêu đề...")
            raw_topics, _ = self._call_segment_llm_with_retries(
                prompt,
                force_ai=force_ai,
                max_retries=max_retries,
                write_llm_raw=True,
            )

        emit_progress(88.0, "segment", "Đang tối ưu độ dài phân đoạn & kẹp ranh giới câu...")

        # 2. Nếu force_ai=False và Gemini không khả dụng: mới dùng fallback chia đều từ câu thật
        # Đã gọi AI xong: nhả chuỗi prompt lớn và danh sách dòng đã format
        if len(sentences) > 200:
            del prompt, formatted_sentences
            gc.collect()

        if not raw_topics:
            raw_topics = self._fallback_segment_from_sentences(sentences, lesson_name)

        # 3. Chuẩn hóa danh sách segments theo đúng hợp đồng dữ liệu SegmentsDTO
        segments_out: List[Dict[str, Any]] = []
        running_start = 0.0

        def resolve_sentence(candidate_id: Any, default_sent: Sentence) -> Sentence:
            if not candidate_id:
                return default_sent
            cid = str(candidate_id).strip()
            if cid in sentence_map:
                return sentence_map[cid]
            norm_cid = cid.upper()
            if norm_cid in sentence_map:
                return sentence_map[norm_cid]
            num_match = re.search(r"\d+", norm_cid)
            if num_match:
                val = int(num_match.group(0))
                padded = f"S{val:04d}"
                if padded in sentence_map:
                    return sentence_map[padded]
                padded5 = f"S{val:05d}"
                if padded5 in sentence_map:
                    return sentence_map[padded5]
                # Nếu LLM nhầm số giây thời gian thành mã câu (ví dụ S0828 -> time ~828s)
                if 0 <= val <= total_duration and sentences:
                    return min(sentences, key=lambda s: abs(s.start - val))
            return default_sent

        # Hậu kiểm ranh giới: không để chủ đề kết thúc ở câu nối/mở ý lửng (đẩy sang đầu chủ đề kế tiếp)
        sentence_idx_map = {s.id: i for i, s in enumerate(sentences)}
        for i in range(len(raw_topics) - 1):
            curr_item = raw_topics[i]
            next_item = raw_topics[i + 1]
            s_obj = resolve_sentence(curr_item.get("start_id"), sentences[min(i, len(sentences) - 1)])
            e_obj = resolve_sentence(curr_item.get("end_id"), sentences[-1])
            s_idx = sentence_idx_map.get(s_obj.id, 0)
            e_idx = sentence_idx_map.get(e_obj.id, len(sentences) - 1)
            shifted = 0
            while shifted < 2 and e_idx > s_idx and _is_dangling_connector(sentences[e_idx].text):
                e_idx -= 1
                shifted += 1
            if shifted > 0:
                curr_item["end_id"] = sentences[e_idx].id
                next_item["start_id"] = sentences[min(len(sentences) - 1, e_idx + 1)].id

        for idx, item in enumerate(raw_topics, start=1):
            start_id = str(item.get("start_id", sentences[0].id))
            end_id = str(item.get("end_id", sentences[-1].id))

            s_obj = resolve_sentence(start_id, sentences[min(idx - 1, len(sentences) - 1)])
            e_obj = resolve_sentence(end_id, sentences[-1])

            seg_start = 0.0 if idx == 1 else round(max(running_start, float(s_obj.start)), 2)
            if idx == len(raw_topics):
                seg_end = total_duration
            else:
                next_item = raw_topics[idx]
                next_s_obj = resolve_sentence(str(next_item.get("start_id", "")), e_obj)
                # Khoảng chết giữa 2 phân đoạn mặc định nối trọn vẹn vào cuối phân đoạn trước
                target_end = float(next_s_obj.start) if next_s_obj.start > e_obj.end else float(e_obj.end)
                raw_end = target_end
                if raw_end >= total_duration or raw_end <= seg_start:
                    remaining_count = max(1, len(raw_topics) - idx + 1)
                    raw_end = seg_start + (total_duration - seg_start) / remaining_count
                max_allowed = total_duration - (len(raw_topics) - idx)
                min_step = 5.0 if total_duration > 30.0 else 1.0
                seg_end = round(max(seg_start + min_step, min(max_allowed, raw_end)), 2)

            if seg_end > total_duration:
                seg_end = total_duration
            if seg_end <= seg_start:
                min_step = 5.0 if total_duration > 30.0 else 1.0
                seg_end = round(min(total_duration, seg_start + min_step), 2)
            running_start = seg_end

            section_no = int(item.get("section_no") or idx)
            section_name = str(item.get("section") or f"{section_no:02d}_Phan{section_no}").strip()
            topic_no = int(item.get("topic_no") or idx)
            topic_title = str(item.get("topic") or f"Phần {idx}: {lesson_name}").strip()
            slug = slugify_vi(str(item.get("slug") or topic_title))

            # Chia nhỏ chủ đề nếu thời lượng dài hơn max_part_duration (tối đa 7 phút = 420 giây)
            seg_dur = seg_end - seg_start
            if seg_dur <= max_part_duration or max_part_duration <= 0:
                seg_idx = len(segments_out) + 1
                segments_out.append({
                    "id": f"seg_ai_{seg_idx:02d}",
                    "section_no": section_no,
                    "section": section_name,
                    "topic_no": topic_no,
                    "topic": topic_title,
                    "slug": slug,
                    "start_id": s_obj.id,
                    "end_id": e_obj.id,
                    "start": seg_start,
                    "end": seg_end,
                    "parts": [{
                        "part": 1,
                        "start": seg_start,
                        "end": seg_end,
                        "file": f"{topic_no:02d}_{slug}.mp4"
                    }]
                })
            else:
                p_start = seg_start
                p_idx = 1
                topic_folder = f"{topic_no:02d}_{slug}"

                # Danh sách câu trong phạm vi của topic này để map mốc câu chuẩn xác
                seg_sentences = [
                    s for s in sentences
                    if s.start >= seg_start - 0.5 and s.end <= seg_end + 0.5
                ]

                while p_start < seg_end - 0.05:
                    remaining_time = seg_end - p_start
                    if remaining_time <= max_part_duration:
                        p_end = seg_end
                        sub_e_obj = e_obj
                    else:
                        rem_parts = max(2, int((remaining_time + max_part_duration - 0.01) // max_part_duration))
                        target_len = remaining_time / rem_parts
                        target_end = p_start + target_len
                        max_allowed_rem = (rem_parts - 1) * max_part_duration

                        # Tìm câu kết thúc trong khoảng hợp lệ:
                        # vừa đảm bảo phần này <= max_part_duration,
                        # vừa đảm bảo thời gian còn lại không bắt các phần sau phải vượt quá max_part_duration
                        valid_candidates = [
                            s for s in seg_sentences
                            if (p_start + 1.0) <= s.end <= (p_start + max_part_duration)
                            and (seg_end - s.end) <= max_allowed_rem
                        ]
                        if valid_candidates:
                            best_sent = min(valid_candidates, key=lambda s: abs(s.end - target_end))
                            p_end = round(best_sent.end, 2)
                            sub_e_obj = best_sent
                        else:
                            p_end = round(min(seg_end, target_end), 2)
                            sub_e_obj = min(sentences, key=lambda s: abs(s.end - p_end))

                    # Đảm bảo p_end luôn tiến về phía trước và không vượt quá seg_end
                    if p_end <= p_start:
                        p_end = round(min(seg_end, p_start + max_part_duration), 2)
                    if p_end > seg_end:
                        p_end = seg_end

                    if p_idx == 1:
                        sub_s_obj = s_obj
                    else:
                        candidates_start = [s for s in seg_sentences if s.start >= p_start - 0.5]
                        sub_s_obj = candidates_start[0] if candidates_start else min(sentences, key=lambda s: abs(s.start - p_start))

                    sub_title = f"{topic_title} (Phần {p_idx})"
                    sub_slug = f"{slug}-phan-{p_idx}"
                    sub_file = f"{topic_folder}/{topic_no:02d}_{slug}_Phan{p_idx}.mp4"
                    seg_idx = len(segments_out) + 1

                    segments_out.append({
                        "id": f"seg_ai_{seg_idx:02d}",
                        "section_no": section_no,
                        "section": section_name,
                        "topic_no": topic_no,
                        "topic": sub_title,
                        "slug": sub_slug,
                        "start_id": sub_s_obj.id,
                        "end_id": sub_e_obj.id,
                        "start": round(p_start, 2),
                        "end": round(p_end, 2),
                        "parts": [{
                            "part": 1,
                            "start": round(p_start, 2),
                            "end": round(p_end, 2),
                            "file": sub_file
                        }]
                    })
                    p_start = p_end
                    p_idx += 1

        # Loại bỏ triệt để các phân đoạn ngắn vô nghĩa (< 5s hoặc 1s gây chật chỗ trên timeline)
        clean_segments: List[Dict[str, Any]] = []
        for s in segments_out:
            dur = s["end"] - s["start"]
            if dur < 5.0 and clean_segments and total_duration > 15.0:
                prev = clean_segments[-1]
                prev["end"] = s["end"]
                prev["end_id"] = s["end_id"]
                if prev.get("parts"):
                    prev["parts"][-1]["end"] = s["end"]
            else:
                clean_segments.append(s)

        if len(clean_segments) > 1 and (clean_segments[0]["end"] - clean_segments[0]["start"]) < 5.0 and total_duration > 15.0:
            first = clean_segments.pop(0)
            clean_segments[0]["start"] = first["start"]
            clean_segments[0]["start_id"] = first["start_id"]
            if clean_segments[0].get("parts"):
                clean_segments[0]["parts"][0]["start"] = first["start"]

        for idx, seg in enumerate(clean_segments, start=1):
            seg["id"] = f"seg_ai_{idx:02d}"
            seg["topic_no"] = idx
            if seg.get("parts") and len(seg["parts"]) == 1:
                seg["parts"][0]["start"] = seg["start"]
                seg["parts"][0]["end"] = seg["end"]

        emit_progress(93.0, "segment", f"Hoàn tất chia {len(clean_segments)} phân đoạn chủ đề.")
        return {
            "video": transcript.video,
            "lesson": lesson_name,
            "mode": "analyzed",
            "reviewed": False,
            "segments": clean_segments
        }

    @staticmethod
    def _fallback_segment_from_sentences(sentences: List[Sentence], lesson_name: str) -> List[Dict[str, Any]]:
        """Chia đoạn dựa trên nội dung câu thực tế khi không gọi được Gemini API."""
        n = len(sentences)
        if n <= 4:
            return [{
                "section_no": 1,
                "section": "01_NoiDungChinh",
                "topic_no": 1,
                "topic": sentences[0].text[:70].rstrip(".") if sentences else lesson_name,
                "start_id": sentences[0].id,
                "end_id": sentences[-1].id
            }]

        # Chia thành các phân đoạn cân đối theo thời lượng (mỗi đoạn không quá 7 phút = 420s) và ranh giới câu tự nhiên
        total_dur = sentences[-1].end - sentences[0].start if sentences else 0.0
        min_segs_by_dur = max(1, int((total_dur + 419.99) // 420.0))
        num_segs = max(min_segs_by_dur, min(24, max(4, n // 80 + 4)))
        chunk_size = max(1, n // num_segs)
        base_section_labels = [
            "GioiThieu",
            "KhaiNiemCoBan",
            "NoiDungTrongTam",
            "PhanTichChiTiet",
            "ThucHanhUngDung",
            "TongKetBaiGiang",
        ]

        topics: List[Dict[str, Any]] = []
        start_idx = 0
        for i in range(num_segs):
            end_idx = (n - 1) if i == num_segs - 1 else min(n - 1, (i + 1) * chunk_size - 1)
            if start_idx >= n:
                break

            # Trích tiêu đề ngắn gọn từ câu đầu tiên của phân đoạn
            first_sent_text = sentences[start_idx].text.strip().rstrip(".?!")
            if len(first_sent_text) > 68:
                first_sent_text = first_sent_text[:65].rsplit(" ", 1)[0] + "..."

            base_label = base_section_labels[min(i, len(base_section_labels) - 1)]
            sec_label = f"{i + 1:02d}_{base_label}"
            topics.append({
                "section_no": i + 1,
                "section": sec_label,
                "topic_no": i + 1,
                "topic": first_sent_text or f"Phần {i + 1}: {lesson_name}",
                "start_id": sentences[start_idx].id,
                "end_id": sentences[end_idx].id
            })
            start_idx = end_idx + 1

        return topics
