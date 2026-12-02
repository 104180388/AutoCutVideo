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

const DEFAULT_PENDING_SEEK_MAX_WAIT_MS = 1500;

/**
 * Kẹp mốc tua vào khoảng hợp lệ `[0, mediaDuration]` khi biết thời lượng thực của thẻ `<video>`.
 */
export function clampSeekTarget(targetTime: number, mediaDuration?: number): number {
  const safeTarget = Number.isFinite(targetTime) ? Math.max(0, targetTime) : 0;
  if (typeof mediaDuration === "number" && Number.isFinite(mediaDuration) && mediaDuration > 0) {
    return Number(Math.min(mediaDuration, safeTarget).toFixed(2));
  }
  return Number(safeTarget.toFixed(2));
}

/**
 * Quyết định có nên ép gán `video.currentTime = targetTime` hay không.
 * Bỏ qua khi `currentTimelineTime` chính là mốc vừa do `onTimeUpdate` tự báo lên
 * VÀ `videoTime` vẫn đang nằm sát mốc đó (< 1.0s), tránh vừa gây giật khi phát
 * vừa vô tình chặn thao tác người dùng tua quay lại một mốc cũ đã từng phát qua.
 */
export function shouldApplyExternalSeek(
  videoTime: number,
  targetTime: number,
  lastReportedTime: number | null,
  currentTimelineTime: number
): boolean {
  if (
    lastReportedTime !== null &&
    Math.abs(currentTimelineTime - lastReportedTime) < 0.05 &&
    Math.abs(videoTime - targetTime) < 1.0
  ) {
    return false;
  }
  return Math.abs(videoTime - targetTime) > 0.05;
}

/**
 * Bỏ qua các event `timeupdate` cũ bắn ra trong lúc trình duyệt đang thực hiện seek bất đồng bộ,
 * có giới hạn thời gian tối đa (`maxWaitMs`) để không bao giờ khóa cứng playhead nếu trình duyệt
 * tự kẹp mốc tua gần cuối video hoặc keyframe.
 */
export function shouldIgnoreStaleTimeUpdate(
  videoTime: number,
  pendingSeekTarget: number | null,
  ageMs = 0,
  maxWaitMs: number = DEFAULT_PENDING_SEEK_MAX_WAIT_MS
): boolean {
  if (pendingSeekTarget === null || ageMs >= maxWaitMs) {
    return false;
  }
  return Math.abs(videoTime - pendingSeekTarget) > 0.6;
}

/**
 * Chỉ giải phóng khóa `pendingSeek` trong `onSeeked` khi trình duyệt đã thực sự khớp mốc mới nhất
 * (không bị một event `seeked` cũ từ thao tác kéo trước đó xóa nhầm) hoặc khóa đã quá hạn.
 */
export function shouldClearPendingSeek(
  videoTime: number,
  pendingSeekTarget: number | null,
  isSeeking: boolean,
  ageMs = 0,
  maxWaitMs: number = DEFAULT_PENDING_SEEK_MAX_WAIT_MS
): boolean {
  if (pendingSeekTarget === null || ageMs >= maxWaitMs) {
    return true;
  }
  if (isSeeking) {
    return false;
  }
  return Math.abs(videoTime - pendingSeekTarget) <= 0.8;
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
