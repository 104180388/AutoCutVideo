"""Module xử lý Speech-to-Text (STT) nâng cao với faster-whisper (Tính năng P02, P03, P04).

Đã được nâng cấp toàn diện:
1. P02: Chống hiện tượng lặp từ vô tận ('kênh kênh kênh...') và ảo giác tiếng Hàn/ngoại ngữ rác (습니다, 로).
2. P03: initial_prompt tích hợp từ điển thuật ngữ CNTT / Web3 / Blockchain chuyên sâu.
3. P04: Cache transcript theo SHA-256 của file video/audio.
4. Tầng hậu xử lý: Tự động chuẩn hóa thuật ngữ chuyên ngành và tách câu đơn chuẩn xác.
5. Tự động vá tương thích PyAV 14+ (khử lỗi metadata_errors).
6. Bộ hiển thị tiến trình thời gian thực (Progress %, tốc độ x realtime, thời gian đã chạy & ETA).
"""

import gc
import hashlib
import json
import logging
import os
import sys
import time
from pathlib import Path
from typing import Optional, List

# Bản vá tương thích giữa faster-whisper và PyAV 14+ (bỏ metadata_errors)
try:
    import av
    _orig_av_open = av.open

    def _patched_av_open(*args, **kwargs):
        kwargs.pop("metadata_errors", None)
        return _orig_av_open(*args, **kwargs)

    av.open = _patched_av_open
except Exception:
    pass

from .models import Sentence, TranscriptOutput
from .prompt_builder import build_initial_prompt
from .config_loader import atomic_write_text, default_ai_config
from .post_processor import post_process_transcript, merge_fragmented_segments, sanitize_transcript_stem

logging.basicConfig(level=logging.INFO, format="%(asctime)s - %(name)s - %(levelname)s - %(message)s")
logger = logging.getLogger("AutoCut.AI.Whisper")

# Đánh dấu máy đã thất bại khi nạp CUDA (thiếu cublas/cudnn). Giữ ở cấp module để
# các lần bóc băng sau đi thẳng vào CPU int8, khỏi nạp model float16 vô ích.
_CUDA_UNAVAILABLE = False


def format_duration(seconds: float) -> str:
    """Định dạng số giây thành chuỗi MM:SS hoặc HH:MM:SS dễ đọc."""
    seconds = max(0, int(round(seconds)))
    h, rem = divmod(seconds, 3600)
    m, s = divmod(rem, 60)
    if h > 0:
        return f"{h:02d}:{m:02d}:{s:02d}"
    return f"{m:02d}:{s:02d}"


def build_progress_bar(percent: float, width: int = 22) -> str:
    """Tạo thanh tiến trình ASCII trực quan."""
    p = max(0.0, min(100.0, percent))
    filled = int(round(width * p / 100.0))
    return "█" * filled + "░" * (width - filled)


def compute_file_sha256(file_path: str, chunk_size: int = 65536) -> str:
    """Tính mã băm SHA-256 của file bằng luồng dữ liệu (chunked 64KB) để giữ RAM dưới 10MB."""
    hasher = hashlib.sha256()
    with open(file_path, "rb") as f:
        while chunk := f.read(chunk_size):
            hasher.update(chunk)
    return hasher.hexdigest()


def clear_all_cache(cache_dir: Optional[str] = None) -> int:
    """Xóa toàn bộ các tệp transcript và audio tạm trong thư mục cache."""
    target_dir = Path(cache_dir or default_ai_config.cache_dir)
    if not target_dir.exists():
        return 0

    count = 0
    for f in target_dir.glob("*_transcript.json"):
        try:
            f.unlink()
            count += 1
        except Exception:
            pass
    for f in target_dir.glob("*_audio.*"):
        try:
            f.unlink()
            count += 1
        except Exception:
            pass
    logger.info(f"Da don dep sach se {count} tep cache tai: {target_dir}")
    return count


def available_ram_mb() -> Optional[float]:
    """RAM còn trống (MB) của máy, hoặc None nếu không đọc được (không phải Windows).

    Dùng để quyết định có giữ model Whisper giữa các video hay không: giữ được
    thì tiết kiệm ~314 MB đỉnh và vài giây nạp lại, nhưng máy sắp hết RAM thì
    phải trả lại ngay.
    """
    if os.name != "nt":
        return None
    try:
        import ctypes
        from ctypes import wintypes

        class MEMORYSTATUSEX(ctypes.Structure):
            _fields_ = [
                ("dwLength", wintypes.DWORD),
                ("dwMemoryLoad", wintypes.DWORD),
                ("ullTotalPhys", ctypes.c_ulonglong),
                ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong),
                ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong),
                ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]

        stat = MEMORYSTATUSEX()
        stat.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
        if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat)):
            return None
        return stat.ullAvailPhys / 1024 / 1024
    except Exception:
        return None


class WhisperTranscriber:
    """Bộ chuyển đổi giọng nói sang văn bản sử dụng faster-whisper (Bản nâng cấp chất lượng cao)."""

    def __init__(
        self,
        model_size: Optional[str] = None,
        language: Optional[str] = None,
        cache_dir: Optional[str] = None,
        device: str = "auto",
        compute_type: str = "auto"
    ):
        self.model_size = model_size or default_ai_config.whisper_model_size
        self.language = language or default_ai_config.whisper_language
        self.cache_dir = cache_dir or default_ai_config.cache_dir
        self.device = device
        self.compute_type = compute_type
        self._model = None

    def _get_model(self):
        """Khởi tạo mô hình Whisper (lazy loading)."""
        global _CUDA_UNAVAILABLE
        if self._model is None:
            from faster_whisper import WhisperModel
            import ctranslate2

            chosen_device = self.device
            chosen_compute = self.compute_type

            if chosen_device == "auto":
                # Máy đã thất bại vì thiếu cublas/cudnn một lần rồi thì vào thẳng
                # CPU: nạp model float16 trên GPU chỉ để lỗi tốn ~2s và 484 MB đỉnh.
                if not _CUDA_UNAVAILABLE and ctranslate2.get_cuda_device_count() > 0:
                    chosen_device = "cuda"
                    chosen_compute = "float16" if chosen_compute == "auto" else chosen_compute
                else:
                    chosen_device = "cpu"
                    chosen_compute = "int8" if chosen_compute == "auto" else chosen_compute

            logger.info(
                f"Dang tai Faster-Whisper model '{self.model_size}' tren thiet bi: {chosen_device} "
                f"(compute_type: {chosen_compute})..."
            )
            self._model = WhisperModel(
                self.model_size,
                device=chosen_device,
                compute_type=chosen_compute
            )
            logger.info("Da tai xong model Whisper.")
        return self._model

    def release_model(self) -> None:
        """Giải phóng trọng số Whisper khỏi RAM ngay sau khi hoàn tất bóc băng."""
        if self._model is not None:
            self._model = None
            gc.collect()

    def get_cache_path(self, file_hash: str) -> Path:
        """Đường dẫn tệp cache theo mã hash SHA-256."""
        return Path(self.cache_dir) / f"{file_hash}_transcript.json"

    @staticmethod
    def _consume_segments_with_progress(segments_gen, total_duration: float) -> list:
        """Duyệt từng segment từ generator của Whisper, trích dict gọn nhẹ và hiển thị tiến trình."""
        raw_segments = []
        start_wall = time.perf_counter()

        for seg in segments_gen:
            processed_audio_sec = float(getattr(seg, "end", 0.0) or 0.0)
            raw_segments.append({
                "start": float(getattr(seg, "start", 0.0) or 0.0),
                "end": processed_audio_sec,
                "text": str(getattr(seg, "text", "") or ""),
            })
            elapsed = max(0.001, time.perf_counter() - start_wall)

            if total_duration and total_duration > 0:
                percent = min(100.0, (processed_audio_sec / total_duration) * 100.0)
                # Phát cho Spring Boot đọc (F10 FR-4) song song với thanh tiến độ bên dưới.
                # Hàm tự giới hạn 1 lần/2 giây và không cho percent lùi.
                try:
                    from .progress import emit_progress
                except ImportError:
                    from progress import emit_progress
                emit_progress(
                    "whisper",
                    processed_audio_sec / total_duration,
                    f"Đã bóc băng {format_duration(processed_audio_sec)}/{format_duration(total_duration)}",
                )
                speed_x = processed_audio_sec / elapsed
                remaining_audio = max(0.0, total_duration - processed_audio_sec)
                eta_sec = (remaining_audio / speed_x) if speed_x > 0.01 else 0.0
                bar = build_progress_bar(percent)
                sys.stdout.write(
                    f"\r[Whisper STT] [{bar}] {percent:5.1f}% | "
                    f"Video: {format_duration(processed_audio_sec)}/{format_duration(total_duration)} | "
                    f"Tốc độ: {speed_x:4.1f}x | Đã chạy: {format_duration(elapsed)} | "
                    f"Còn lại (ETA): ~{format_duration(eta_sec)}   "
                )
                sys.stdout.flush()

        if raw_segments and total_duration and total_duration > 0:
            total_elapsed = time.perf_counter() - start_wall
            bar = build_progress_bar(100.0)
            sys.stdout.write(
                f"\r[Whisper STT] [{bar}] 100.0% | "
                f"Video: {format_duration(total_duration)}/{format_duration(total_duration)} | "
                f"Hoàn tất trong: {format_duration(total_elapsed)}                        \n"
            )
            sys.stdout.flush()

        return raw_segments

    def transcribe(
        self,
        media_path: str,
        outline_text: Optional[str] = None,
        force_recompute: bool = False,
        output_file: Optional[str] = None,
        release_after_use: bool = True,
    ) -> TranscriptOutput:
        """Thực hiện bóc băng video/audio và trả về TranscriptOutput theo chuẩn Mục 5.1.

        ``release_after_use=False`` giữ model trong RAM để video kế tiếp không phải
        nạp lại (nạp model ``small`` int8 tốn ~314 MB và vài giây). Mặc định vẫn
        giải phóng như cũ để không đổi hành vi khi chỉ bóc băng một lần.
        """
        media_p = Path(media_path)
        if not media_p.exists():
            raise FileNotFoundError(f"Không tìm thấy tệp phương tiện: {media_path}")

        logger.info(f"Dang tinh SHA-256 hash cho tep {media_p.name}...")
        file_hash = compute_file_sha256(str(media_p))
        cache_file = self.get_cache_path(file_hash)

        if not force_recompute and cache_file.exists():
            logger.info(f"[CACHE HIT] Da tim thay transcript co san cho hash {file_hash[:8]}... Dang tai tu cache.")
            with open(cache_file, "r", encoding="utf-8") as f:
                data = json.load(f)
            transcript_obj = TranscriptOutput.model_validate(data)
            transcript_obj = post_process_transcript(transcript_obj)

            if output_file:
                out_p = Path(output_file)
                if out_p.parent.name == "transcripts":
                    clean_stem = sanitize_transcript_stem(out_p.name.replace("_transcript.json", "").replace(".json", ""))
                    out_p = out_p.parent / f"{clean_stem}_transcript.json"
                atomic_write_text(out_p, transcript_obj.model_dump_json(indent=2, exclude_none=True))
            return transcript_obj

        use_outline = getattr(default_ai_config, "use_outline_as_prompt", True)
        effective_outline = outline_text if use_outline else None

        groq_api_key = (
            getattr(default_ai_config, "whisper_api_key", None)
            or os.getenv("WHISPER_API_KEY")
        )
        if groq_api_key and groq_api_key.startswith("gsk_"):
            try:
                from .groq_service import transcribe_with_groq
                logger.info(f"[*] Su dung Groq Whisper Cloud API cho {media_p.name}...")
                try:
                    groq_res = transcribe_with_groq(
                        media_path,
                        api_key=groq_api_key,
                        output_file=output_file,
                        outline_text=effective_outline,
                    )
                except TypeError:
                    groq_res = transcribe_with_groq(media_path, api_key=groq_api_key, output_file=output_file)
                atomic_write_text(cache_file, groq_res.model_dump_json(indent=2, exclude_none=True))
                return groq_res
            except Exception as groq_err:
                logger.warning(f"[!] Groq API gap su co ({groq_err}), chuyen sang chay offline Faster-Whisper...")

        logger.info(f"[CACHE MISS] Chua co cache cho {media_p.name}. Tien hanh boc bang voi Whisper...")

        initial_prompt = build_initial_prompt(effective_outline)
        logger.info(f"Da tao initial_prompt nang cao: '{initial_prompt}'")

        transcribe_kwargs = dict(
            language=self.language,
            vad_filter=True,
            vad_parameters=dict(
                min_silence_duration_ms=default_ai_config.vad_min_silence_duration_ms,
                speech_pad_ms=default_ai_config.vad_speech_pad_ms,
                threshold=0.5
            ),
            word_timestamps=False,
            condition_on_previous_text=False,
            no_repeat_ngram_size=3,
            repetition_penalty=1.2,
            beam_size=getattr(default_ai_config, "whisper_beam_size", 5),
            best_of=max(1, getattr(default_ai_config, "whisper_beam_size", 5)),
            temperature=[0.0, 0.2, 0.4],
            compression_ratio_threshold=2.2,
            log_prob_threshold=-1.0,
            no_speech_threshold=0.6,
            initial_prompt=initial_prompt
        )

        # failed=True cho tới khi bóc băng xong: mọi lỗi (kể cả lỗi của nhánh
        # fallback CPU) đều phải giải phóng model để không giữ 314 MB rác.
        failed = True
        try:
            model = self._get_model()
            segments_gen, info = model.transcribe(str(media_p), **transcribe_kwargs)
            media_duration = float(info.duration) if info and info.duration else 0.0
            raw_segments = self._consume_segments_with_progress(segments_gen, media_duration)
            failed = False
        except RuntimeError as e:
            if ("cublas" in str(e).lower() or "cudnn" in str(e).lower() or "cuda" in str(e).lower()) and self.device in ("auto", "cuda"):
                logger.warning(
                    f"[CUDA WARNING] Khong tim thay thu vien CUDA DLLs ({e}). "
                    f"Tu dong chuyen sang chay bang CPU (int8)..."
                )
                global _CUDA_UNAVAILABLE
                _CUDA_UNAVAILABLE = True
                from faster_whisper import WhisperModel
                self.release_model()
                self.device = "cpu"
                self.compute_type = "int8"
                self._model = WhisperModel(self.model_size, device="cpu", compute_type="int8")
                segments_gen, info = self._model.transcribe(str(media_p), **transcribe_kwargs)
                media_duration = float(info.duration) if info and info.duration else 0.0
                raw_segments = self._consume_segments_with_progress(segments_gen, media_duration)
                failed = False
            else:
                raise
        finally:
            # Giữ model khi caller báo còn video khác cần bóc băng (nạp lại tốn
            # ~314 MB đỉnh + vài giây), nhưng luôn giải phóng khi gặp lỗi.
            if release_after_use or failed:
                self.release_model()

        total_segments = len(raw_segments)
        logger.info(f"Whisper hoan thanh: nhan dien duoc {total_segments} raw segments.")

        merged_items = merge_fragmented_segments(raw_segments)
        del raw_segments
        total_merged = len(merged_items)
        logger.info(f"Sau khi chuan hoa & tach cau don: {total_merged} cau hoan chinh (tu {total_segments} segments).")

        digit_count = 5 if total_merged > 9999 else 4
        sentences: List[Sentence] = []

        for idx, item in enumerate(merged_items, start=1):
            sentence_id = f"S{idx:0{digit_count}d}"
            sentences.append(
                Sentence(
                    id=sentence_id,
                    start=item["start"],
                    end=item["end"],
                    text=item["text"]
                )
            )

        total_duration = round(info.duration, 2) if info and info.duration else (
            sentences[-1].end if sentences else 0.0
        )
        del merged_items

        transcript_output = TranscriptOutput(
            video=media_p.name,
            duration=total_duration,
            sentences=sentences
        )

        atomic_write_text(cache_file, transcript_output.model_dump_json(indent=2, exclude_none=True))
        logger.info(f"Da luu transcript vao cache: {cache_file}")

        if output_file:
            out_p = Path(output_file)
            if out_p.parent.name == "transcripts":
                clean_stem = sanitize_transcript_stem(out_p.name.replace("_transcript.json", "").replace(".json", ""))
                out_p = out_p.parent / f"{clean_stem}_transcript.json"
            atomic_write_text(out_p, transcript_output.model_dump_json(indent=2, exclude_none=True))
            logger.info(f"Đã xuất tệp transcript: {out_p}")

        return transcript_output
