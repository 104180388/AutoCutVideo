/**
 * Hybrid Smooth AI Progress Engine (2.0):
 * - Chế độ ước lượng (khi API đồng bộ): đường cong tiệm cận theo thời lượng video,
 *   chia dải thật cho nhiều clip nối tiếp và tự học tốc độ thực tế qua EWMA (bỏ qua cache hit).
 * - Chế độ Hybrid (khi nhận sự kiện thật từ backend/SSE F10): bám chặt mốc thật của server
 *   và tự bò tiệm cận trong khung an toàn của chặng hiện tại (Sub-stage Creep), không bao giờ
 *   vượt chặng sớm hay tụt lùi.
 * - Nội suy 60fps bằng Exponential Damping độc lập FPS (`stepDisplayPercent`) + hiển thị
 *   trung thực `Math.floor` (`formatDisplayPercent`, không hiện 100% khi chưa xong).
 */

export type AnalysisStageId = "probe" | "whisper" | "segment" | "sync";
export type ServerStageId = "probe" | "extract" | "whisper" | "refine" | "segment" | "sync";

export interface AnalysisProgressStep {
  id: string;
  title: string;
  description?: string;
  status: "pending" | "running" | "completed" | "error";
}

export interface StorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
}

export interface ClipProgressRange {
  start: number;
  end: number;
  estimatedSec: number;
}

export interface AnalysisProgressInput {
  clipDurationsSec: number[];
  activeClipIndex: number;
  clipElapsedSec: number;
  totalElapsedSec: number;
  previousPercent?: number;
  forceRefresh?: boolean;
  secPerVideoSec?: number;
}

export interface AnalysisProgressSnapshot {
  percent: number;
  stage: AnalysisStageId;
  actionText: string;
  steps: AnalysisProgressStep[];
}

export interface HybridTargetInput {
  serverPercent: number;
  serverStage?: string | null;
  serverStageEnd?: number;
  sinceServerEventSec: number;
  previousTarget?: number;
  isDone?: boolean;
}

export interface DampingOptions {
  isFinishing?: boolean;
}

export const ANALYSIS_SPEED_STORAGE_KEY = "autocut_analyze_speed_v1";
export const BASE_OVERHEAD_SEC = 12;
export const DEFAULT_SEC_PER_VIDEO_SEC = 0.085; // ~5.1s xử lý cho mỗi phút video
export const MIN_SEC_PER_VIDEO_SEC = 0.03;
export const MAX_SEC_PER_VIDEO_SEC = 0.45;
export const MIN_ESTIMATE_SEC = 14;
export const MAX_ESTIMATE_SEC = 480;
export const MAX_RUNNING_PERCENT = 96;

/** Khớp 100% thang chặng F10 (backend/ai/progress.py FR-5). */
export const F10_STAGE_RANGES: Record<ServerStageId, readonly [number, number]> = {
  probe: [0, 5],
  extract: [5, 10],
  whisper: [10, 70],
  refine: [70, 85],
  segment: [85, 100],
  sync: [95, 100],
};

const INITIAL_CLIP_FRACTION = 0.03;
const SUB_STAGE_SAFETY_MARGIN = 1.5;
const MIN_REAL_RUN_ELAPSED_SEC = 4;
const MIN_REAL_RUN_DURATION_SEC = 10;
const EWMA_ALPHA = 0.3;
const MAX_DAMPING_DT_SEC = 0.1;
const NORMAL_DAMPING_SPEED = 3.2;
const FINISH_DAMPING_SPEED = 10.0;
const SNAP_EPSILON = 0.08;

const STAGE_ORDER: readonly AnalysisStageId[] = ["probe", "whisper", "segment", "sync"];

const STAGE_STEP_TEMPLATES: readonly {
  stage: AnalysisStageId;
  id: string;
  title: string;
  description: string;
}[] = [
  {
    stage: "probe",
    id: "step-probe",
    title: "1. Kiểm tra cấu trúc media & tách âm thanh",
    description: "Xác thực luồng video, kênh âm thanh và chuẩn bị dữ liệu đầu vào cho AI.",
  },
  {
    stage: "whisper",
    id: "step-whisper",
    title: "2. Nhận dạng giọng nói (Whisper Speech-to-Text)",
    description: "Bóc băng từng câu thoại kèm mốc thời gian chính xác cho toàn bộ video.",
  },
  {
    stage: "segment",
    id: "step-segment",
    title: "3. Tinh chỉnh câu thoại & phân đoạn chủ đề AI",
    description: "Sửa chính tả thuật ngữ và chia bài giảng thành các phân đoạn logic.",
  },
  {
    stage: "sync",
    id: "step-sync",
    title: "4. Đồng bộ dữ liệu lên Timeline Studio",
    description: "Kẹp mốc thời gian, khởi tạo các phân đoạn và sẵn sàng biên tập.",
  },
];

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value));
}

function resolveDefaultStorage(): StorageLike | null {
  if (typeof window === "undefined") return null;
  try {
    return window.localStorage;
  } catch {
    return null;
  }
}

export function formatElapsedClock(elapsedSec: number): string {
  const safeSec = Number.isFinite(elapsedSec) && elapsedSec > 0 ? Math.floor(elapsedSec) : 0;
  const mins = Math.floor(safeSec / 60);
  const secs = safeSec % 60;
  return `${String(mins).padStart(2, "0")}:${String(secs).padStart(2, "0")}`;
}

/**
 * Hiển thị số % trung thực: dùng `Math.floor` khi đang chạy (tối đa 99%),
 * chỉ trả 100 khi đã thực sự hoàn tất (`isDone = true`).
 */
export function formatDisplayPercent(displayPercent: number, isDone: boolean = false): number {
  const safe = Number.isFinite(displayPercent) ? displayPercent : 0;
  if (isDone) {
    if (safe >= 99.5) return 100;
    return clamp(Math.floor(safe), 0, 100);
  }
  return clamp(Math.floor(safe), 0, 99);
}

export function loadAnalysisSpeedRate(storage?: StorageLike | null): number {
  const target = storage === undefined ? resolveDefaultStorage() : storage;
  if (!target) return DEFAULT_SEC_PER_VIDEO_SEC;

  try {
    const raw = target.getItem(ANALYSIS_SPEED_STORAGE_KEY);
    if (!raw) return DEFAULT_SEC_PER_VIDEO_SEC;
    const parsed = Number.parseFloat(raw);
    if (!Number.isFinite(parsed)) return DEFAULT_SEC_PER_VIDEO_SEC;
    return clamp(parsed, MIN_SEC_PER_VIDEO_SEC, MAX_SEC_PER_VIDEO_SEC);
  } catch {
    return DEFAULT_SEC_PER_VIDEO_SEC;
  }
}

export function recordAnalysisSpeedSample(
  videoDurationSec: number,
  actualElapsedSec: number,
  storage?: StorageLike | null
): number {
  const current = loadAnalysisSpeedRate(storage);
  if (
    !Number.isFinite(videoDurationSec) ||
    !Number.isFinite(actualElapsedSec) ||
    videoDurationSec < MIN_REAL_RUN_DURATION_SEC ||
    actualElapsedSec < MIN_REAL_RUN_ELAPSED_SEC
  ) {
    return current;
  }

  const netProcessingSec = Math.max(1, actualElapsedSec - BASE_OVERHEAD_SEC);
  const observedRate = clamp(
    netProcessingSec / videoDurationSec,
    MIN_SEC_PER_VIDEO_SEC,
    MAX_SEC_PER_VIDEO_SEC
  );
  const updated = Number(
    clamp(
      current * (1 - EWMA_ALPHA) + observedRate * EWMA_ALPHA,
      MIN_SEC_PER_VIDEO_SEC,
      MAX_SEC_PER_VIDEO_SEC
    ).toFixed(4)
  );

  const target = storage === undefined ? resolveDefaultStorage() : storage;
  if (target) {
    try {
      target.setItem(ANALYSIS_SPEED_STORAGE_KEY, String(updated));
    } catch {
      return current;
    }
  }
  return updated;
}

export function estimateClipAnalysisSeconds(
  durationSec: number,
  secPerVideoSec: number = DEFAULT_SEC_PER_VIDEO_SEC
): number {
  const safeDuration = Number.isFinite(durationSec) && durationSec > 0 ? durationSec : 0;
  const safeRate = Number.isFinite(secPerVideoSec)
    ? clamp(secPerVideoSec, MIN_SEC_PER_VIDEO_SEC, MAX_SEC_PER_VIDEO_SEC)
    : DEFAULT_SEC_PER_VIDEO_SEC;
  return clamp(BASE_OVERHEAD_SEC + safeDuration * safeRate, MIN_ESTIMATE_SEC, MAX_ESTIMATE_SEC);
}

export function computeClipProgressRanges(
  clipDurationsSec: number[],
  secPerVideoSec: number = DEFAULT_SEC_PER_VIDEO_SEC
): ClipProgressRange[] {
  const durations = clipDurationsSec.length > 0 ? clipDurationsSec : [60];
  const estimates = durations.map((d) => estimateClipAnalysisSeconds(d, secPerVideoSec));
  const totalEstimate = estimates.reduce((sum, sec) => sum + sec, 0);

  let cursor = 0;
  return estimates.map((estimatedSec, idx) => {
    const start = cursor;
    const isLast = idx === estimates.length - 1;
    const end = isLast
      ? MAX_RUNNING_PERCENT
      : Number((cursor + (estimatedSec / totalEstimate) * MAX_RUNNING_PERCENT).toFixed(2));
    cursor = end;
    return { start, end, estimatedSec };
  });
}

export function normalizeServerStage(stage: string | null | undefined): AnalysisStageId {
  switch ((stage || "").trim().toLowerCase()) {
    case "probe":
    case "extract":
      return "probe";
    case "whisper":
      return "whisper";
    case "refine":
    case "segment":
      return "segment";
    case "sync":
      return "sync";
    default:
      return "whisper";
  }
}

function resolveStage(clipFraction: number): AnalysisStageId {
  if (clipFraction < 0.12) return "probe";
  if (clipFraction < 0.68) return "whisper";
  if (clipFraction < 0.93) return "segment";
  return "sync";
}

export function buildStepsForStage(stage: AnalysisStageId): AnalysisProgressStep[] {
  const activeIdx = STAGE_ORDER.indexOf(stage);
  return STAGE_STEP_TEMPLATES.map((tpl, idx) => ({
    id: tpl.id,
    title: tpl.title,
    description: tpl.description,
    status: idx < activeIdx ? "completed" : idx === activeIdx ? "running" : "pending",
  }));
}

function buildActionText(
  stage: AnalysisStageId,
  clipIndex: number,
  totalClips: number,
  clipElapsedSec: number,
  totalElapsedSec: number,
  estimatedSec: number,
  forceRefresh: boolean
): string {
  const prefix = totalClips > 1 ? `[Video ${clipIndex + 1}/${totalClips}] ` : "";
  const elapsedLabel = formatElapsedClock(totalElapsedSec);

  if (clipElapsedSec > estimatedSec * 1.3) {
    return `${prefix}Video dài, AI vẫn đang xử lý (${elapsedLabel})...`;
  }

  const clockSuffix = totalElapsedSec >= 15 ? ` (${elapsedLabel})` : "";
  switch (stage) {
    case "probe":
      return forceRefresh
        ? `${prefix}Chạy lại AI từ đầu (bỏ qua cache)...`
        : `${prefix}Đang kiểm tra media & tách âm thanh...`;
    case "whisper":
      return `${prefix}Đang bóc băng Whisper STT${clockSuffix}...`;
    case "segment":
      return `${prefix}AI đang tinh chỉnh & phân đoạn${clockSuffix}...`;
    case "sync":
      return `${prefix}Đang đồng bộ lên Timeline${clockSuffix}...`;
  }
}

export function computeAnalysisProgressSnapshot(
  input: AnalysisProgressInput
): AnalysisProgressSnapshot {
  const rate = input.secPerVideoSec ?? DEFAULT_SEC_PER_VIDEO_SEC;
  const ranges = computeClipProgressRanges(input.clipDurationsSec, rate);
  const clipIdx = clamp(Math.floor(input.activeClipIndex), 0, ranges.length - 1);
  const range = ranges[clipIdx];

  const clipElapsed = Math.max(0, Number.isFinite(input.clipElapsedSec) ? input.clipElapsedSec : 0);
  const totalElapsed = Math.max(
    clipElapsed,
    Number.isFinite(input.totalElapsedSec) ? input.totalElapsedSec : clipElapsed
  );
  const tau = Math.max(5, range.estimatedSec / 2.0);
  const rawFraction = 1 - Math.exp(-clipElapsed / tau);
  const clipFraction = INITIAL_CLIP_FRACTION + (1 - INITIAL_CLIP_FRACTION) * rawFraction;

  const computedPercent = range.start + (range.end - range.start) * clipFraction;
  const previousFloor =
    Number.isFinite(input.previousPercent) && (input.previousPercent ?? 0) > 0
      ? (input.previousPercent as number)
      : 0;
  const percent = Number(
    clamp(Math.max(previousFloor, computedPercent), 0, MAX_RUNNING_PERCENT).toFixed(2)
  );

  const stage = resolveStage(clipFraction);
  const actionText = buildActionText(
    stage,
    clipIdx,
    ranges.length,
    clipElapsed,
    totalElapsed,
    range.estimatedSec,
    input.forceRefresh === true
  );

  return {
    percent,
    stage,
    actionText,
    steps: buildStepsForStage(stage),
  };
}

/**
 * Sub-stage Creep (chế độ Hybrid F10):
 * Bám chặt mốc `serverPercent`, tự bò tiệm cận tới trần an toàn `stageEnd - 1.5%`
 * trong lúc chờ sự kiện kế tiếp để thanh luôn sống mà không bao giờ vượt sang chặng sau.
 */
export function computeHybridTargetPercent(input: HybridTargetInput): number {
  if (input.isDone) return 100;

  const serverP = clamp(
    Number.isFinite(input.serverPercent) ? input.serverPercent : 0,
    0,
    MAX_RUNNING_PERCENT
  );
  const prevFloor = clamp(
    Number.isFinite(input.previousTarget) ? (input.previousTarget as number) : 0,
    0,
    MAX_RUNNING_PERCENT
  );

  const stageKey = (input.serverStage || "").trim().toLowerCase() as ServerStageId;
  const stageBounds = stageKey in F10_STAGE_RANGES ? F10_STAGE_RANGES[stageKey] : undefined;
  const rawStageEnd =
    typeof input.serverStageEnd === "number" && Number.isFinite(input.serverStageEnd)
      ? input.serverStageEnd
      : stageBounds?.[1] ?? MAX_RUNNING_PERCENT;

  const ceiling = clamp(
    Math.max(serverP, rawStageEnd - SUB_STAGE_SAFETY_MARGIN),
    0,
    MAX_RUNNING_PERCENT
  );
  const sinceSec = Math.max(
    0,
    Number.isFinite(input.sinceServerEventSec) ? input.sinceServerEventSec : 0
  );
  const headroom = Math.max(0, ceiling - serverP);
  const stageTau = Math.max(8, headroom * 0.8);
  const crept = headroom > 0 ? serverP + headroom * (1 - Math.exp(-sinceSec / stageTau)) : serverP;

  return Number(clamp(Math.max(prevFloor, crept), 0, MAX_RUNNING_PERCENT).toFixed(2));
}

/**
 * Exponential Damping độc lập FPS cho vòng `requestAnimationFrame`:
 * Kéo `currentDisplay` đuổi theo `targetPercent` mượt mà ở 60Hz/120Hz,
 * kẹp `dt <= 0.1s` để không giật khi quay lại từ tab ẩn và không bao giờ tụt lùi.
 */
export function stepDisplayPercent(
  currentDisplay: number,
  targetPercent: number,
  dtSec: number,
  options: DampingOptions = {}
): number {
  const isFinishing = options.isFinishing === true;
  const maxBound = isFinishing ? 100 : MAX_RUNNING_PERCENT;
  const safeCurrent = clamp(Number.isFinite(currentDisplay) ? currentDisplay : 0, 0, maxBound);
  const safeTarget = clamp(Number.isFinite(targetPercent) ? targetPercent : safeCurrent, safeCurrent, maxBound);
  const clampedDt = clamp(Number.isFinite(dtSec) ? dtSec : 0, 0, MAX_DAMPING_DT_SEC);

  if (safeTarget <= safeCurrent || clampedDt === 0) {
    return safeCurrent;
  }

  const speed = isFinishing ? FINISH_DAMPING_SPEED : NORMAL_DAMPING_SPEED;
  const next = safeCurrent + (safeTarget - safeCurrent) * (1 - Math.exp(-speed * clampedDt));

  if (Math.abs(safeTarget - next) < SNAP_EPSILON) {
    return safeTarget;
  }
  return clamp(Math.max(safeCurrent, next), 0, maxBound);
}

export function createCompletedAnalysisSteps(): AnalysisProgressStep[] {
  return STAGE_STEP_TEMPLATES.map((tpl) => ({
    id: tpl.id,
    title: tpl.title,
    description: tpl.description,
    status: "completed",
  }));
}

export function markActiveStepError(steps: AnalysisProgressStep[]): AnalysisProgressStep[] {
  let marked = false;
  return steps.map((step) => {
    if (!marked && step.status === "running") {
      marked = true;
      return { ...step, status: "error" };
    }
    return step;
  });
}
