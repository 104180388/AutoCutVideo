"""Unit tests for scripts/clean_ai_data.py (manual-test cleanup helper)."""

from pathlib import Path

from scripts.clean_ai_data import clean_ai_data, main


def _seed_workspace(root: Path) -> None:
    (root / "transcripts").mkdir(parents=True)
    (root / "segments").mkdir(parents=True)
    (root / "cache").mkdir(parents=True)
    (root / "uploads").mkdir(parents=True)

    # Protected Git-tracked sample files & .gitkeep
    (root / "transcripts" / ".gitkeep").write_text("", encoding="utf-8")
    (root / "transcripts" / "javascript_transcript.json").write_text("{}", encoding="utf-8")
    (root / "transcripts" / "web3-lecture_transcript.json").write_text("{}", encoding="utf-8")
    (root / "segments" / "segments_javascript.json").write_text("{}", encoding="utf-8")

    # Generated files & subdirs from manual runs
    (root / "transcripts" / "10mintest_transcript.json").write_text("{}", encoding="utf-8")
    (root / "segments" / "segments_10mintest.json").write_text("{}", encoding="utf-8")
    nested_seg = root / "segments" / "multi_topic_dir"
    nested_seg.mkdir()
    (nested_seg / "01_intro.json").write_text("{}", encoding="utf-8")

    (root / "cache" / "abc123_transcript.json").write_text("{}", encoding="utf-8")
    (root / "cache" / "llm_raw.json").write_text("{}", encoding="utf-8")
    nested_cache = root / "cache" / "temp_url_audio"
    nested_cache.mkdir()
    (nested_cache / "clip.mp3").write_bytes(b"123")

    # Untouched unrelated folder
    (root / "uploads" / "10mintest.mp4").write_bytes(b"video")


def test_clean_default_removes_generated_files_and_keeps_samples(tmp_path: Path):
    _seed_workspace(tmp_path)

    result = clean_ai_data(tmp_path)

    # Protected sample files and uploads remain intact
    assert (tmp_path / "transcripts" / ".gitkeep").exists()
    assert (tmp_path / "transcripts" / "javascript_transcript.json").exists()
    assert (tmp_path / "transcripts" / "web3-lecture_transcript.json").exists()
    assert (tmp_path / "segments" / "segments_javascript.json").exists()
    assert (tmp_path / "uploads" / "10mintest.mp4").exists()

    # Generated files and subdirectories are removed
    assert not (tmp_path / "transcripts" / "10mintest_transcript.json").exists()
    assert not (tmp_path / "segments" / "segments_10mintest.json").exists()
    assert not (tmp_path / "segments" / "multi_topic_dir").exists()
    assert not (tmp_path / "cache" / "abc123_transcript.json").exists()
    assert not (tmp_path / "cache" / "llm_raw.json").exists()
    assert not (tmp_path / "cache" / "temp_url_audio").exists()

    # Root target folders themselves remain
    assert (tmp_path / "transcripts").is_dir()
    assert (tmp_path / "segments").is_dir()
    assert (tmp_path / "cache").is_dir()

    assert len(result["removed"]) == 6
    assert len(result["kept"]) == 4
    assert result["errors"] == []


def test_clean_all_removes_sample_files_but_keeps_gitkeep(tmp_path: Path):
    _seed_workspace(tmp_path)

    result = clean_ai_data(tmp_path, include_tracked=True)

    assert (tmp_path / "transcripts" / ".gitkeep").exists()
    assert not (tmp_path / "transcripts" / "javascript_transcript.json").exists()
    assert not (tmp_path / "transcripts" / "web3-lecture_transcript.json").exists()
    assert not (tmp_path / "segments" / "segments_javascript.json").exists()
    assert len(result["removed"]) == 9
    assert len(result["kept"]) == 1


def test_clean_dry_run_does_not_delete_anything(tmp_path: Path):
    _seed_workspace(tmp_path)

    result = clean_ai_data(tmp_path, dry_run=True)

    assert (tmp_path / "transcripts" / "10mintest_transcript.json").exists()
    assert (tmp_path / "segments" / "segments_10mintest.json").exists()
    assert (tmp_path / "cache" / "llm_raw.json").exists()
    assert len(result["removed"]) == 6
    assert result["errors"] == []


def test_clean_handles_missing_dirs_and_permission_errors(tmp_path: Path, monkeypatch):
    (tmp_path / "cache").mkdir()
    locked = tmp_path / "cache" / "locked.json"
    removable = tmp_path / "cache" / "removable.json"
    locked.write_text("{}", encoding="utf-8")
    removable.write_text("{}", encoding="utf-8")

    orig_unlink = Path.unlink

    def fake_unlink(self: Path, *args, **kwargs):
        if self.name == "locked.json":
            raise PermissionError("file in use")
        return orig_unlink(self, *args, **kwargs)

    monkeypatch.setattr(Path, "unlink", fake_unlink)

    result = clean_ai_data(tmp_path)

    assert locked.exists()
    assert not removable.exists()
    assert len(result["removed"]) == 1
    assert len(result["errors"]) == 1


def test_cli_main_exits_zero_and_cleans(tmp_path: Path, capsys):
    _seed_workspace(tmp_path)

    exit_code = main(["--root", str(tmp_path)])
    out = capsys.readouterr().out

    assert exit_code == 0
    assert not (tmp_path / "cache" / "llm_raw.json").exists()
    assert "Da xoa" in out
