/**
 * Các hàm thuần đồng bộ tua (scrub/seek) giữa Timeline, thẻ <video> và HTTP 206 stream.
 */

export interface ByteRangeResult {
  kind: "full" | "partial" | "invalid";
  start: number;
  end: number;
}

const DEFAULT_MAX_OPEN_CHUNK_BYTES = 2 * 1024 * 1024; // 2 MB

/**
 * Tính mốc giây tua tương ứng vị trí chuột trên track timeline, trừ phần padding-right
 * để vạch đỏ playhead khớp chính xác con trỏ.
 */
export function computeScrubTime(
  clientX: number,
  rectLeft: number,
  rectWidth: number,
  paddingRight: number,
  totalDuration: number
): number {
  const effectiveWidth = Math.max(1, rectWidth - Math.max(0, paddingRight));
  const ratio = Math.max(0, Math.min(1, (clientX - rectLeft) / effectiveWidth));
  return Number((ratio * Math.max(0, totalDuration)).toFixed(1));
}

/**
 * Quyết định có nên ép gán `video.currentTime = targetTime` hay không.
 * Bỏ qua khi `currentTimelineTime` chính là mốc vừa do `onTimeUpdate` tự báo lên
 * để triệt tiêu vòng lặp tự kéo lùi khung hình (stutter) khi đang phát.
 */
export function shouldApplyExternalSeek(
  videoTime: number,
  targetTime: number,
  lastReportedTime: number | null,
  currentTimelineTime: number
): boolean {
  if (
    lastReportedTime !== null &&
    Math.abs(currentTimelineTime - lastReportedTime) < 0.05
  ) {
    return false;
  }
  return Math.abs(videoTime - targetTime) > 0.05;
}

/**
 * Bỏ qua các event `timeupdate` cũ bắn ra trong lúc trình duyệt đang thực hiện seek bất đồng bộ,
 * tránh kéo giật playhead quay ngược về vị trí trước khi tua.
 */
export function shouldIgnoreStaleTimeUpdate(
  videoTime: number,
  pendingSeekTarget: number | null
): boolean {
  if (pendingSeekTarget === null) {
    return false;
  }
  return Math.abs(videoTime - pendingSeekTarget) > 0.6;
}

/**
 * Đồng bộ thời lượng thật của video đơn vào `joinedVideos[0]` khi metadata tải xong,
 * tránh `Math.min(activeClip.duration, ...)` khóa trần mốc tua ở giá trị dự phòng 60s/120s.
 */
export function syncSingleClipDuration<
  T extends { duration: number; startOffset: number; endOffset: number },
>(clips: T[], realDuration: number): T[] {
  if (!Array.isArray(clips) || clips.length !== 1 || !isFinite(realDuration) || realDuration <= 0) {
    return clips;
  }
  const clip = clips[0];
  const rounded = Number(realDuration.toFixed(1));
  if (Math.abs(clip.duration - rounded) < 0.1 && Math.abs(clip.endOffset - rounded) < 0.1) {
    return clips;
  }
  return [
    {
      ...clip,
      duration: rounded,
      startOffset: 0,
      endOffset: rounded,
    },
  ];
}

/**
 * Parse header `Range: bytes=start-end` chuẩn RFC 7233 (hỗ trợ suffix `-500`, chặn range sai,
 * và giới hạn kích thước chunk mở để kéo tua nhanh không nghẽn stream).
 */
export function parseByteRange(
  rangeHeader: string | null,
  fileSize: number,
  maxOpenChunkBytes: number = DEFAULT_MAX_OPEN_CHUNK_BYTES
): ByteRangeResult {
  if (!isFinite(fileSize) || fileSize <= 0) {
    return { kind: "invalid", start: 0, end: 0 };
  }
  if (!rangeHeader || !rangeHeader.startsWith("bytes=")) {
    return { kind: "full", start: 0, end: fileSize - 1 };
  }

  const spec = rangeHeader.slice("bytes=".length).split(",")[0].trim();
  const dashIdx = spec.indexOf("-");
  if (dashIdx < 0) {
    return { kind: "invalid", start: 0, end: 0 };
  }

  const rawStart = spec.slice(0, dashIdx).trim();
  const rawEnd = spec.slice(dashIdx + 1).trim();

  let start: number;
  let end: number;

  if (rawStart === "") {
    // Suffix range: "bytes=-500"
    const suffixLen = Number.parseInt(rawEnd, 10);
    if (!Number.isFinite(suffixLen) || suffixLen <= 0) {
      return { kind: "invalid", start: 0, end: 0 };
    }
    start = Math.max(0, fileSize - suffixLen);
    end = fileSize - 1;
  } else {
    start = Number.parseInt(rawStart, 10);
    if (!Number.isFinite(start) || start < 0 || start >= fileSize) {
      return { kind: "invalid", start: 0, end: 0 };
    }
    if (rawEnd === "") {
      const cap = Math.max(64 * 1024, maxOpenChunkBytes);
      end = Math.min(fileSize - 1, start + cap - 1);
    } else {
      const parsedEnd = Number.parseInt(rawEnd, 10);
      if (!Number.isFinite(parsedEnd) || parsedEnd < start) {
        return { kind: "invalid", start: 0, end: 0 };
      }
      end = Math.min(fileSize - 1, parsedEnd);
    }
  }

  return { kind: "partial", start, end };
}
