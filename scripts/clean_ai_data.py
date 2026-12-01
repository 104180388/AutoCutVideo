"""Lenh terminal lam sach thu muc transcripts/, segments/ va cache/ phuc vu test tay."""

import argparse
from pathlib import Path
import shutil
import sys
from typing import Dict, List, Optional, Sequence

PROJECT_ROOT = Path(__file__).resolve().parent.parent
TARGET_DIRS = ("transcripts", "segments", "cache")
ALWAYS_KEEP = frozenset({".gitkeep"})
TRACKED_SAMPLE_FILES = {
    "transcripts": frozenset({"javascript_transcript.json", "web3-lecture_transcript.json"}),
    "segments": frozenset({"segments_javascript.json"}),
    "cache": frozenset(),
}


def clean_ai_data(
    root: Path = PROJECT_ROOT,
    include_tracked: bool = False,
    dry_run: bool = False,
) -> Dict[str, List[str]]:
    """Xoa cac file/thu muc sinh ra trong transcripts/, segments/, cache/.

    Mac dinh giu lai .gitkeep va cac file mau da track tren Git de khong lam ban git status.
    """
    removed: List[str] = []
    kept: List[str] = []
    errors: List[str] = []

    for dir_name in TARGET_DIRS:
        target_dir = root / dir_name
        if not target_dir.is_dir():
            continue

        protected = set(ALWAYS_KEEP)
        if not include_tracked:
            protected.update(TRACKED_SAMPLE_FILES.get(dir_name, ()))

        for entry in sorted(target_dir.iterdir(), key=lambda p: p.name.lower()):
            rel_path = f"{dir_name}/{entry.name}"
            if not entry.is_dir() and entry.name in protected:
                kept.append(rel_path)
                continue

            if dry_run:
                removed.append(rel_path)
                continue

            try:
                if entry.is_dir():
                    shutil.rmtree(entry)
                else:
                    entry.unlink()
                removed.append(rel_path)
            except OSError as err:
                errors.append(f"{rel_path}: {err}")

    return {"removed": removed, "kept": kept, "errors": errors}


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Lam sach cac file trong transcripts/, segments/ va cache/ de test tay.",
    )
    parser.add_argument(
        "--all",
        action="store_true",
        dest="include_tracked",
        help="Xoa ca cac file mau da track tren Git (chi giu lai .gitkeep).",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Chi liet ke cac file se xoa, khong xoa that.",
    )
    parser.add_argument(
        "--root",
        type=Path,
        default=PROJECT_ROOT,
        help="Thu muc goc du an (mac dinh: thu muc chua repo).",
    )
    args = parser.parse_args(argv)

    result = clean_ai_data(
        root=args.root.resolve(),
        include_tracked=args.include_tracked,
        dry_run=args.dry_run,
    )

    action = "[DRY-RUN] Se xoa" if args.dry_run else "Da xoa"
    for item in result["removed"]:
        print(f"  - {action}: {item}")
    for item in result["kept"]:
        print(f"  * Giu lai: {item}")
    for err in result["errors"]:
        print(f"  ! Loi khi xoa: {err}", file=sys.stderr)

    print(
        f"[CLEAN-AI] {action} {len(result['removed'])} muc | "
        f"Giu lai {len(result['kept'])} muc | Loi: {len(result['errors'])}"
    )
    return 1 if result["errors"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
