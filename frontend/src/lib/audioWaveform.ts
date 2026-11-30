import type { TranscriptData } from "@/types";

export const AUDIO_TRACK_VISIBILITY_KEY = "autocut_timeline_audio_visible";

export interface StorageLike {
  getItem?: (key: string) => string | null;
  setItem?: (key: string, value: string) => void;
}

export interface BuildWaveformBarsOptions {
  count?: number;
  duration: number;
  transcript?: Pick<TranscriptData, "sentences"> | null;
}

export interface ComputeWaveformBarStateOptions {
  barIndex: number;
  barCount: number;
  baseHeight: number;
  currentTime: number;
  totalDuration: number;
  deletedGaps: Array<{ start: number; end: number }>;
  isPlaying: boolean;
  isMuted: boolean;
  volume: number;
  isVisible: boolean;
}

export interface WaveformBarState {
  scale: number;
  isInDeletedGap: boolean;
  isPlayed: boolean;
  isNearPlayhead: boolean;
  isAnimating: boolean;
  animationDurationMs: number;
  animationDelayMs: number;
}

function getDefaultStorage(): StorageLike | null {
  if (typeof window === "undefined") {
    return null;
  }
  try {
    return window.localStorage;
  } catch {
    return null;
  }
}

/** Đọc trạng thái ẩn/hiện track Âm thanh từ storage (mặc định: hiện). */
export function loadAudioTrackVisible(storage?: StorageLike | null): boolean {
  const target = storage === undefined ? getDefaultStorage() : storage;
  if (!target?.getItem) {
    return true;
  }
  try {
    return target.getItem(AUDIO_TRACK_VISIBILITY_KEY) !== "false";
  } catch {
    return true;
  }
}

/** Lưu trạng thái ẩn/hiện track Âm thanh vào storage an toàn. */
export function saveAudioTrackVisible(
  visible: boolean,
  storage?: StorageLike | null
): void {
  const target = storage === undefined ? getDefaultStorage() : storage;
  if (!target?.setItem) {
    return;
  }
  try {
    target.setItem(AUDIO_TRACK_VISIBILITY_KEY, visible ? "true" : "false");
  } catch {
    // Bỏ qua lỗi quota hoặc private mode của trình duyệt
  }
}

/**
 * Tạo biên độ từng cột sóng âm dựa trên mật độ lời thoại trong transcript (nếu có),
 * kết hợp nhịp dao động tự nhiên và kẹp biên [16, 98].
 */
export function buildWaveformBars({
  count = 96,
  duration,
  transcript,
}: BuildWaveformBarsOptions): number[] {
  const safeCount = Math.max(1, Math.round(count));
  const safeDuration = Math.max(1, duration);
  const sentences = transcript?.sentences ?? [];
  const stepSec = safeDuration / safeCount;
  const bars: number[] = [];

  for (let i = 0; i < safeCount; i++) {
    const slotStart = i * stepSec;
    const slotEnd = slotStart + stepSec;
    const harmonic =
      Math.sin(i * 0.34) * 0.35 +
      Math.cos(i * 0.78) * 0.25 +
      Math.abs(Math.sin((i + 1) * 19.3)) * 0.4;

    if (sentences.length > 0) {
      let overlap = 0;
      for (const s of sentences) {
        if (s.end <= slotStart || s.start >= slotEnd) continue;
        const inter = Math.min(slotEnd, s.end) - Math.max(slotStart, s.start);
        overlap += Math.max(0, inter) / Math.max(0.01, stepSec);
        if (overlap >= 1) break;
      }
      const clampedOverlap = Math.min(1, overlap);
      const raw =
        clampedOverlap > 0.05
          ? 48 + clampedOverlap * 28 + harmonic * 24
          : 18 + harmonic * 14;
      bars.push(Math.min(98, Math.max(16, Math.round(raw))));
    } else {
      const raw = 44 + harmonic * 44;
      bars.push(Math.min(96, Math.max(22, Math.round(raw))));
    }
  }

  return bars;
}

/** Tính toán scale động, pha animation GPU và trạng thái tương tác quanh playhead. */
export function computeWaveformBarState({
  barIndex,
  barCount,
  baseHeight,
  currentTime,
  totalDuration,
  deletedGaps,
  isPlaying,
  isMuted,
  volume,
  isVisible,
}: ComputeWaveformBarStateOptions): WaveformBarState {
  const safeCount = Math.max(1, barCount);
  const safeDuration = Math.max(1, totalDuration);
  const barTime = ((barIndex + 0.5) / safeCount) * safeDuration;

  const isInDeletedGap = deletedGaps.some(
    (g) => barTime >= g.start && barTime <= g.end
  );
  const isPlayed = barTime <= currentTime;
  const proximityWindow = Math.max(1.2, safeDuration * 0.03);
  const distToPlayhead = Math.abs(barTime - currentTime);
  const isNearPlayhead = !isInDeletedGap && distToPlayhead <= proximityWindow;

  const clampedVol = isMuted ? 0 : Math.max(0, Math.min(100, volume)) / 100;
  const isAnimating =
    isVisible && isPlaying && clampedVol > 0 && !isInDeletedGap;

  let scale = 1;
  if (isInDeletedGap) {
    scale = 0.16;
  } else if (clampedVol === 0) {
    scale = 0.2;
  } else {
    const heightNormalized = Math.max(0.2, Math.min(1, baseHeight / 100));
    const proximityBoost = isNearPlayhead
      ? (1 - distToPlayhead / proximityWindow) * 0.18
      : 0;
    const rawScale = (0.55 + 0.45 * clampedVol) * (0.88 + heightNormalized * 0.16) + proximityBoost;
    scale = Number(Math.min(1.16, Math.max(0.2, rawScale)).toFixed(3));
  }

  const animationDurationMs = 540 + (barIndex % 6) * 75;
  const animationDelayMs = -((barIndex * 73) % 720);

  return {
    scale,
    isInDeletedGap,
    isPlayed,
    isNearPlayhead,
    isAnimating,
    animationDurationMs,
    animationDelayMs,
  };
}
