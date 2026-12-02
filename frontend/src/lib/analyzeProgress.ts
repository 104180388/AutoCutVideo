export type AnalyzeStage =
  | "prepare"
  | "transcribe"
  | "refine"
  | "segment"
  | "finalize"
  | "completed"
  | "failed";

export interface AnalyzeProgressStep {
  id: string;
  title: string;
  description: string;
  status: "pending" | "running" | "completed" | "error";
}

export interface AnalyzeProgressSnapshot {
  analysisId?: string;
  status: "running" | "completed" | "failed";
  percent: number;
  stage: AnalyzeStage;
  message: string;
  current?: number;
  total?: number;
  updatedAt?: number;
}

export interface SmoothProgressStepInput {
  displayed: number;
  target: number;
  softCeiling: number;
  ticksSinceLastCreep: number;
  creepEveryTicks?: number;
}

export interface SmoothProgressStepOutput {
  nextDisplayed: number;
  nextTicksSinceLastCreep: number;
}

const ORDERED_STAGES: ReadonlyArray<{
  stage: Exclude<AnalyzeStage, "completed" | "failed">;
  id: string;
  title: string;
  defaultDescription: string;
}> = [
  {
    stage: "prepare",
    id: "step-prepare",
    title: "1. Kiểm tra nguồn media & bộ nhớ đệm (cache)",
    defaultDescription: "Xác thực video nguồn, đối chiếu cache SHA-256 và chuẩn bị luồng âm thanh.",
  },
  {
    stage: "transcribe",
    id: "step-transcribe",
    title: "2. Tách audio & nhận dạng giọng nói (Whisper STT)",
    defaultDescription: "Trích xuất audio và bóc băng từng đoạn lời thoại theo mốc thời gian.",
  },
  {
    stage: "refine",
    id: "step-refine",
    title: "3. Hiệu đính chính tả & tách câu đơn (AI Refiner)",
    defaultDescription: "Chuẩn hóa thuật ngữ chuyên ngành, dấu câu và tách câu đơn theo từng lô.",
  },
  {
    stage: "segment",
    id: "step-segment",
    title: "4. Phân đoạn chủ đề & kẹp mốc thời gian (AI Segmenter)",
    defaultDescription: "Phân tích ngữ nghĩa, đặt tiêu đề chủ đề và tối ưu độ dài mỗi phân đoạn.",
  },
  {
    stage: "finalize",
    id: "step-finalize",
    title: "5. Chấm điểm cắt âm học & đồng bộ Timeline Studio",
    defaultDescription: "Tính cut_points, căn chỉnh ranh giới và dựng các khối phân đoạn lên Timeline.",
  },
];

let analysisIdCounter = 0;

/**
 * Tạo analysisId hợp lệ với regex backend `^[a-zA-Z0-9_-]{8,64}$`.
 */
export function createAnalysisId(): string {
  analysisIdCounter = (analysisIdCounter + 1) % 10000;
  const rand = Math.random().toString(36).slice(2, 8);
  return `ana_${Date.now().toString(36)}_${analysisIdCounter}_${rand}`;
}

/**
 * Dựng danh sách 5 bước tiến độ thật theo stage hiện tại từ Backend/Python.
 */
export function buildAnalyzeProgressSteps(
  stage: AnalyzeStage,
  current?: number,
  total?: number,
  detailMessage?: string,
  failedAtStage?: AnalyzeStage
): AnalyzeProgressStep[] {
  if (stage === "completed") {
    return ORDERED_STAGES.map((def) => ({
      id: def.id,
      title: def.title,
      description: def.defaultDescription,
      status: "completed",
    }));
  }

  const effectiveStage = stage === "failed" ? failedAtStage || "prepare" : stage;
  const activeIdx = Math.max(
    0,
    ORDERED_STAGES.findIndex((s) => s.stage === effectiveStage)
  );

  return ORDERED_STAGES.map((def, idx) => {
    let status: AnalyzeProgressStep["status"];
    if (idx < activeIdx) {
      status = "completed";
    } else if (idx === activeIdx) {
      status = stage === "failed" ? "error" : "running";
    } else {
      status = "pending";
    }

    let description = def.defaultDescription;
    if (idx === activeIdx) {
      const counterSuffix =
        typeof current === "number" && typeof total === "number" && total > 0
          ? ` (${current}/${total})`
          : "";
      if (detailMessage && detailMessage.trim()) {
        description =
          counterSuffix && !detailMessage.includes(`${current}/${total}`)
            ? `${detailMessage.trim()}${counterSuffix}`
            : detailMessage.trim();
      } else if (counterSuffix) {
        description = `${def.defaultDescription}${counterSuffix}`;
      }
    }

    return {
      id: def.id,
      title: def.title,
      description,
      status,
    };
  });
}

/**
 * Quy đổi tiến độ (0..100%) của clip thứ `clipIndex` sang tiến độ tổng thể (0..100%)
 * theo tỷ trọng thời lượng của từng video trên Timeline.
 */
export function computeWeightedClipProgress(
  clipDurations: number[],
  clipIndex: number,
  clipPercent: number
): number {
  const clampedClip = Math.max(0, Math.min(100, Number.isFinite(clipPercent) ? clipPercent : 0));
  if (!clipDurations || clipDurations.length === 0) {
    return Number(clampedClip.toFixed(1));
  }
  const safeDurations = clipDurations.map((d) => (Number.isFinite(d) && d > 0 ? d : 1));
  const totalDur = safeDurations.reduce((sum, d) => sum + d, 0);
  if (totalDur <= 0) {
    return Number(clampedClip.toFixed(1));
  }
  const safeIdx = Math.max(0, Math.min(safeDurations.length - 1, clipIndex));
  const completedBefore = safeDurations
    .slice(0, safeIdx)
    .reduce((sum, d) => sum + d, 0);
  const currentContribution = safeDurations[safeIdx] * (clampedClip / 100);
  const overall = ((completedBefore + currentContribution) / totalDur) * 100;
  return Number(Math.max(0, Math.min(100, overall)).toFixed(1));
}

/**
 * Tính trần mềm (soft ceiling) nằm gọn trong phạm vi giai đoạn hiện tại để thanh % có thể
 * nhích từng 1% mượt mà trong khi chờ API AI nhưng KHÔNG BAO GIỜ vượt sang giai đoạn sau.
 */
export function getStageSoftCeiling(
  stage: AnalyzeStage,
  realPercent: number,
  current?: number,
  total?: number
): number {
  const safeReal = Math.max(0, Math.min(100, Number.isFinite(realPercent) ? realPercent : 0));
  switch (stage) {
    case "prepare":
      return Math.max(Math.floor(safeReal), 9);
    case "transcribe":
      if (typeof current === "number" && typeof total === "number" && total > 1) {
        const perChunkSpan = 32 / total;
        return Math.min(41, Math.max(Math.floor(safeReal), Math.floor(safeReal + Math.max(1, perChunkSpan - 1))));
      }
      return Math.max(Math.floor(safeReal), 41);
    case "refine":
      if (typeof current === "number" && typeof total === "number" && total > 1) {
        const perBatchSpan = 28 / total;
        return Math.min(71, Math.max(Math.floor(safeReal), Math.floor(safeReal + Math.max(1, perBatchSpan))));
      }
      return Math.max(Math.floor(safeReal), 71);
    case "segment":
      if (typeof current === "number" && typeof total === "number" && total > 1) {
        const perWinSpan = 14 / total;
        return Math.min(92, Math.max(Math.floor(safeReal), Math.floor(safeReal + Math.max(1, perWinSpan))));
      }
      return Math.max(Math.floor(safeReal), 92);
    case "finalize":
      return Math.max(Math.floor(safeReal), 98);
    case "completed":
      return 100;
    case "failed":
      return Math.floor(safeReal);
  }
}

/**
 * Bước nhảy hiển thị thanh % theo từng 1% một (không nhảy cóc):
 * - Nếu tiến độ thật từ Backend (`target`) cao hơn số đang hiển thị -> tăng đúng +1% mỗi nhịp.
 * - Nếu đã đuổi kịp `target` nhưng đang chờ trong giai đoạn hiện tại -> nhích chậm +1% sau mỗi
 *   `creepEveryTicks` nhịp, dừng tại `softCeiling` của đúng giai đoạn đó.
 */
export function stepSmoothAnalyzePercent(
  input: SmoothProgressStepInput
): SmoothProgressStepOutput {
  const cur = Math.max(0, Math.min(100, Math.floor(input.displayed)));
  const realTarget = Math.max(0, Math.min(100, Math.round(input.target)));
  const creepEvery = Math.max(1, Math.floor(input.creepEveryTicks ?? 24));

  if (cur < realTarget) {
    return {
      nextDisplayed: cur + 1,
      nextTicksSinceLastCreep: 0,
    };
  }

  const ceiling = Math.max(realTarget, Math.min(99, Math.floor(input.softCeiling)));
  if (cur < ceiling) {
    const nextTicks = input.ticksSinceLastCreep + 1;
    if (nextTicks >= creepEvery) {
      return {
        nextDisplayed: cur + 1,
        nextTicksSinceLastCreep: 0,
      };
    }
    return {
      nextDisplayed: cur,
      nextTicksSinceLastCreep: nextTicks,
    };
  }

  return {
    nextDisplayed: cur,
    nextTicksSinceLastCreep: 0,
  };
}
