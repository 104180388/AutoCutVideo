"""Hồi quy cho hotfix f10/analyze_media_lookup.

Bảo vệ 2 hành vi đã từng sai và gây lỗi EMPTY_TRANSCRIPT trên UI:

1. Dò tệp media phải đệ quy có giới hạn — clip đã cắt nằm ở
   ``output/<bài giảng>/<phần>/<clip>.mp4`` (3 cấp) phải tìm thấy.
2. ``force`` không được chặn nhánh dùng transcript có sẵn khi không có tệp gốc,
   nếu không người dùng bấm "Phân tích lại" là chắc chắn nhận lỗi.
"""
from pathlib import Path

import pytest

from backend.ai import cli


@pytest.fixture()
def sandbox(tmp_path, monkeypatch):
    """Trỏ các hằng đường dẫn của cli vào thư mục tạm."""
    media_root = tmp_path / "output"
    (media_root / "Bai01" / "01_mo-dau").mkdir(parents=True, exist_ok=True)
    deep_clip = media_root / "Bai01" / "01_mo-dau" / "clip_that.mp4"
    deep_clip.write_bytes(b"\x00" * 2048)

    root_file = media_root / "cap1.mp4"
    root_file.write_bytes(b"\x00" * 1024)

    transcripts = tmp_path / "transcripts"
    transcripts.mkdir(exist_ok=True)
    cache = tmp_path / "cache"
    cache.mkdir(exist_ok=True)

    monkeypatch.setattr(cli, "PROJECT_ROOT", tmp_path)
    monkeypatch.setattr(cli, "TRANSCRIPTS_DIR", transcripts)
    return {
        "root": tmp_path,
        "media": media_root,
        "deep": deep_clip,
        "shallow": root_file,
        "transcripts": transcripts,
        "cache": cache,
    }


def test_iter_media_files_is_recursive_and_finds_deep_clip(sandbox):
    """Clip ở cấp 3 phải được tìm thấy (trước đây iterdir() chỉ thấy cấp 1)."""
    found = list(cli._iter_media_files(sandbox["media"]))

    assert sandbox["deep"] in found, (
        "Clip trong output/<bài>/<phần>/ không được tìm thấy — đây chính là lỗi "
        "EMPTY_TRANSCRIPT khi phân tích clip đã cắt"
    )
    assert sandbox["shallow"] in found


def test_iter_media_files_stops_at_max_depth(sandbox):
    """Phải dừng đúng độ sâu, không quét lan vô hạn."""
    too_deep = sandbox["media"] / "a" / "b" / "c" / "d" / "qua_sau.mp4"
    too_deep.parent.mkdir(parents=True, exist_ok=True)
    too_deep.write_bytes(b"\x00" * 512)

    found = list(cli._iter_media_files(sandbox["media"], max_depth=3))
    assert too_deep not in found, "Đã vượt quá MEDIA_SEARCH_MAX_DEPTH"


def test_iter_media_files_ignores_non_media(sandbox):
    """Chỉ trả tệp media, không trả .json/.txt."""
    (sandbox["media"] / "ghi_chu.txt").write_text("x", encoding="utf-8")
    found = list(cli._iter_media_files(sandbox["media"]))
    assert all(p.suffix.lower() in {".mp4", ".mov", ".mkv", ".webm", ".m4v", ".mp3", ".wav", ".m4a"}
               for p in found)


def test_force_without_source_file_falls_back_to_existing_transcript(sandbox, monkeypatch):
    """`--force` mà không có tệp gốc thì phải dùng transcript có sẵn.

    Đây là lỗi người dùng gặp: bấm "Phân tích lại" trên video đã bị xoá tệp gốc
    -> luôn EMPTY_TRANSCRIPT dù transcripts/ vẫn còn dữ liệu.

    Lưu ý: cli.py có nhánh sinh câu GIẢ khi biến môi trường PYTEST_CURRENT_TEST
    tồn tại. Phải vô hiệu hoá nó, nếu không test sẽ xanh giả (nhận 8 câu bịa
    thay vì câu thật từ transcripts/).
    """
    import json

    monkeypatch.delenv("PYTEST_CURRENT_TEST", raising=False)

    name = "bai_giang_that.mp4"
    payload = {
        "video": name,
        "duration": 120.0,
        "sentences": [
            {"id": "S0001", "start": 0.0, "end": 3.0, "text": "Câu thoại thật thứ nhất trong bài giảng."},
            {"id": "S0002", "start": 3.0, "end": 6.0, "text": "Câu thoại thật thứ hai của bài giảng."},
            {"id": "S0003", "start": 6.0, "end": 9.0, "text": "Câu thoại thật thứ ba của bài giảng."},
        ],
    }
    # cli đọc transcript theo tên đã chuẩn hoá; ghi cả 2 biến thể cho chắc.
    for stem in (cli.clean_video_filename(name), cli.sanitize_transcript_stem(cli.clean_video_filename(name))):
        (sandbox["transcripts"] / f"{stem}_transcript.json").write_text(
            json.dumps(payload, ensure_ascii=False), encoding="utf-8"
        )

    # Không có tệp media nào khớp tên -> unique_vids rỗng, đúng tình huống lỗi.
    result = cli._find_matching_transcript_or_video(
        video_name=name,
        lesson="probe",
        file_hash=None,
        duration=120.0,
        force=True,
    )

    assert result is not None
    texts = [s.text for s in result.sentences]
    assert len(texts) >= 2, (
        "force=true không có tệp gốc phải rơi về transcript có sẵn, "
        "không được trả transcript rỗng"
    )
    assert "Câu thoại thật thứ nhất trong bài giảng." in texts, (
        "Phải dùng nội dung THẬT từ transcripts/, không phải câu bịa của nhánh "
        f"PYTEST_CURRENT_TEST. Thực tế nhận được: {texts[:2]}"
    )
