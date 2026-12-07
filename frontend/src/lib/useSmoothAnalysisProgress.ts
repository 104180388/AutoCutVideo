"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import {
  type AnalysisProgressStep,
  type AnalysisStageId,
  buildStepsForStage,
  computeAnalysisProgressSnapshot,
  computeHybridTargetPercent,
  createCompletedAnalysisSteps,
  formatDisplayPercent,
  formatElapsedClock,
  loadAnalysisSpeedRate,
  markActiveStepError,
  normalizeServerStage,
  stepDisplayPercent,
} from "./analysisProgress";

export interface ServerProgressUpdate {
  stage?: string | null;
  percent: number;
  stageEnd?: number;
  message?: string;
}

export interface StartAnalysisProgressOptions {
  clipDurationsSec: number[];
  forceRefresh?: boolean;
}

export interface SmoothAnalysisProgressState {
  isRunning: boolean;
  isCompleted: boolean;
  displayPercent: number;
  displayIntPercent: number;
  stage: AnalysisStageId;
  actionText: string;
  steps: AnalysisProgressStep[];
  error: string | null;
}

export interface SmoothAnalysisProgressController extends SmoothAnalysisProgressState {
  start: (options: StartAnalysisProgressOptions) => void;
  advanceClip: (nextClipIndex: number) => void;
  reportServerProgress: (update: ServerProgressUpdate) => void;
  finish: (completionText: string) => Promise<void>;
  fail: (errorMessage: string, actionText?: string) => void;
  reset: () => void;
}

type ProgressPhase = "idle" | "running" | "finishing" | "completed" | "error";

interface ServerAnchor {
  percent: number;
  stage: string | null;
  stageEnd?: number;
  message: string;
  receivedAtMs: number;
}

const COMMIT_DELTA_THRESHOLD = 0.25;
const FINISH_HOLD_MS = 380;
const FINISH_HIDDEN_TAB_TIMEOUT_MS = 650;

const INITIAL_STATE: SmoothAnalysisProgressState = {
  isRunning: false,
  isCompleted: false,
  displayPercent: 0,
  displayIntPercent: 0,
  stage: "probe",
  actionText: "",
  steps: [],
  error: null,
};

/**
 * Nguồn tiến độ phân tích AI duy nhất (Single Source of Truth) với vòng `requestAnimationFrame`
 * 60fps + Exponential Damping + Sub-stage Creep (sẵn sàng cắm thẳng sự kiện SSE F10 qua `reportServerProgress`).
 */
export function useSmoothAnalysisProgress(): SmoothAnalysisProgressController {
  const [uiState, setUiState] = useState<SmoothAnalysisProgressState>(INITIAL_STATE);

  const phaseRef = useRef<ProgressPhase>("idle");
  const runIdRef = useRef<number>(0);
  const runStartMsRef = useRef<number>(0);
  const clipStartMsRef = useRef<number>(0);
  const clipDurationsRef = useRef<number[]>([60]);
  const activeClipIndexRef = useRef<number>(0);
  const forceRefreshRef = useRef<boolean>(false);
  const speedRateRef = useRef<number>(loadAnalysisSpeedRate(null));
  const serverAnchorRef = useRef<ServerAnchor | null>(null);

  const targetPercentRef = useRef<number>(0);
  const displayPercentRef = useRef<number>(0);
  const lastFrameMsRef = useRef<number>(0);
  const lastCommittedDisplayRef = useRef<number>(0);
  const lastCommittedTextRef = useRef<string>("");
  const lastCommittedStageRef = useRef<AnalysisStageId>("probe");
  const currentTextRef = useRef<string>("");
  const currentStageRef = useRef<AnalysisStageId>("probe");

  const rafIdRef = useRef<number | null>(null);
  const timeoutIdRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const finishResolveRef = useRef<(() => void) | null>(null);

  const stopScheduledWork = useCallback(() => {
    if (rafIdRef.current !== null && typeof cancelAnimationFrame === "function") {
      cancelAnimationFrame(rafIdRef.current);
      rafIdRef.current = null;
    }
    if (timeoutIdRef.current !== null) {
      clearTimeout(timeoutIdRef.current);
      timeoutIdRef.current = null;
    }
  }, []);

  const settlePendingFinish = useCallback(() => {
    if (finishResolveRef.current) {
      const resolve = finishResolveRef.current;
      finishResolveRef.current = null;
      resolve();
    }
  }, []);

  const scheduleFrame = useCallback(() => {
    if (typeof requestAnimationFrame !== "function") return;
    const activeRunId = runIdRef.current;

    const tick = (nowMs: number) => {
      if (runIdRef.current !== activeRunId) return;
      const phase = phaseRef.current;
      if (phase !== "running" && phase !== "finishing") {
        rafIdRef.current = null;
        return;
      }

      const prevMs = lastFrameMsRef.current || nowMs;
      const dtSec = Math.max(0, (nowMs - prevMs) / 1000);
      lastFrameMsRef.current = nowMs;

      if (phase === "running") {
        const totalElapsedSec = Math.max(0, (nowMs - runStartMsRef.current) / 1000);
        const anchor = serverAnchorRef.current;

        if (anchor) {
          const sinceSec = Math.max(0, (nowMs - anchor.receivedAtMs) / 1000);
          targetPercentRef.current = computeHybridTargetPercent({
            serverPercent: anchor.percent,
            serverStage: anchor.stage,
            serverStageEnd: anchor.stageEnd,
            sinceServerEventSec: sinceSec,
            previousTarget: targetPercentRef.current,
          });
          currentStageRef.current = normalizeServerStage(anchor.stage);
          const clockSuffix = totalElapsedSec >= 15 ? ` (${formatElapsedClock(totalElapsedSec)})` : "";
          currentTextRef.current = anchor.message
            ? `${anchor.message}${clockSuffix}`
            : `AI đang xử lý${clockSuffix}...`;
        } else {
          const clipElapsedSec = Math.max(0, (nowMs - clipStartMsRef.current) / 1000);
          const snap = computeAnalysisProgressSnapshot({
            clipDurationsSec: clipDurationsRef.current,
            activeClipIndex: activeClipIndexRef.current,
            clipElapsedSec,
            totalElapsedSec,
            previousPercent: targetPercentRef.current,
            forceRefresh: forceRefreshRef.current,
            secPerVideoSec: speedRateRef.current,
          });
          targetPercentRef.current = snap.percent;
          currentStageRef.current = snap.stage;
          currentTextRef.current = snap.actionText;
        }

        displayPercentRef.current = stepDisplayPercent(
          displayPercentRef.current,
          targetPercentRef.current,
          dtSec,
          { isFinishing: false }
        );

        const displayChanged =
          Math.abs(displayPercentRef.current - lastCommittedDisplayRef.current) >=
          COMMIT_DELTA_THRESHOLD;
        const textChanged = currentTextRef.current !== lastCommittedTextRef.current;
        const stageChanged = currentStageRef.current !== lastCommittedStageRef.current;

        if (displayChanged || textChanged || stageChanged) {
          lastCommittedDisplayRef.current = displayPercentRef.current;
          lastCommittedTextRef.current = currentTextRef.current;
          lastCommittedStageRef.current = currentStageRef.current;
          const pct = displayPercentRef.current;
          const stage = currentStageRef.current;
          const text = currentTextRef.current;

          setUiState((prev) => ({
            ...prev,
            isRunning: true,
            isCompleted: false,
            displayPercent: pct,
            displayIntPercent: formatDisplayPercent(pct, false),
            stage,
            actionText: text,
            steps: stageChanged || prev.steps.length === 0 ? buildStepsForStage(stage) : prev.steps,
          }));
        }

        rafIdRef.current = requestAnimationFrame(tick);
        return;
      }

      // phase === "finishing": lướt dứt khoát tới 100%
      displayPercentRef.current = stepDisplayPercent(displayPercentRef.current, 100, dtSec, {
        isFinishing: true,
      });

      const reachedEnd = displayPercentRef.current >= 99.95;
      const pct = reachedEnd ? 100 : displayPercentRef.current;
      displayPercentRef.current = pct;

      if (reachedEnd || Math.abs(pct - lastCommittedDisplayRef.current) >= COMMIT_DELTA_THRESHOLD) {
        lastCommittedDisplayRef.current = pct;
        setUiState((prev) => ({
          ...prev,
          displayPercent: pct,
          displayIntPercent: formatDisplayPercent(pct, reachedEnd),
        }));
      }

      if (reachedEnd) {
        rafIdRef.current = null;
        if (timeoutIdRef.current !== null) {
          clearTimeout(timeoutIdRef.current);
        }
        timeoutIdRef.current = setTimeout(() => {
          if (runIdRef.current !== activeRunId) return;
          timeoutIdRef.current = null;
          phaseRef.current = "completed";
          setUiState((prev) => ({
            ...prev,
            isRunning: false,
            isCompleted: true,
            displayPercent: 100,
            displayIntPercent: 100,
            steps: createCompletedAnalysisSteps(),
          }));
          settlePendingFinish();
        }, FINISH_HOLD_MS);
        return;
      }

      rafIdRef.current = requestAnimationFrame(tick);
    };

    rafIdRef.current = requestAnimationFrame(tick);
  }, [settlePendingFinish]);

  const start = useCallback(
    (options: StartAnalysisProgressOptions) => {
      stopScheduledWork();
      settlePendingFinish();

      runIdRef.current += 1;
      const nowMs = typeof performance !== "undefined" ? performance.now() : Date.now();
      phaseRef.current = "running";
      runStartMsRef.current = nowMs;
      clipStartMsRef.current = nowMs;
      lastFrameMsRef.current = nowMs;
      clipDurationsRef.current =
        options.clipDurationsSec.length > 0 ? options.clipDurationsSec : [60];
      activeClipIndexRef.current = 0;
      forceRefreshRef.current = options.forceRefresh === true;
      speedRateRef.current = loadAnalysisSpeedRate();
      serverAnchorRef.current = null;

      const initialSnap = computeAnalysisProgressSnapshot({
        clipDurationsSec: clipDurationsRef.current,
        activeClipIndex: 0,
        clipElapsedSec: 0,
        totalElapsedSec: 0,
        previousPercent: 0,
        forceRefresh: forceRefreshRef.current,
        secPerVideoSec: speedRateRef.current,
      });

      targetPercentRef.current = initialSnap.percent;
      displayPercentRef.current = initialSnap.percent;
      lastCommittedDisplayRef.current = initialSnap.percent;
      lastCommittedTextRef.current = initialSnap.actionText;
      lastCommittedStageRef.current = initialSnap.stage;
      currentTextRef.current = initialSnap.actionText;
      currentStageRef.current = initialSnap.stage;

      setUiState({
        isRunning: true,
        isCompleted: false,
        displayPercent: initialSnap.percent,
        displayIntPercent: formatDisplayPercent(initialSnap.percent, false),
        stage: initialSnap.stage,
        actionText: initialSnap.actionText,
        steps: initialSnap.steps,
        error: null,
      });

      scheduleFrame();
    },
    [scheduleFrame, settlePendingFinish, stopScheduledWork]
  );

  const advanceClip = useCallback((nextClipIndex: number) => {
    if (phaseRef.current !== "running") return;
    const nowMs = typeof performance !== "undefined" ? performance.now() : Date.now();
    activeClipIndexRef.current = nextClipIndex;
    clipStartMsRef.current = nowMs;
    serverAnchorRef.current = null;
  }, []);

  const reportServerProgress = useCallback((update: ServerProgressUpdate) => {
    if (phaseRef.current !== "running") return;
    const nowMs = typeof performance !== "undefined" ? performance.now() : Date.now();
    serverAnchorRef.current = {
      percent: update.percent,
      stage: update.stage ?? null,
      stageEnd: update.stageEnd,
      message: update.message || "",
      receivedAtMs: nowMs,
    };
    targetPercentRef.current = computeHybridTargetPercent({
      serverPercent: update.percent,
      serverStage: update.stage,
      serverStageEnd: update.stageEnd,
      sinceServerEventSec: 0,
      previousTarget: targetPercentRef.current,
    });
  }, []);

  const finish = useCallback(
    (completionText: string): Promise<void> => {
      const activeRunId = runIdRef.current;
      phaseRef.current = "finishing";
      targetPercentRef.current = 100;
      currentStageRef.current = "sync";
      currentTextRef.current = completionText;
      lastCommittedTextRef.current = completionText;
      lastCommittedStageRef.current = "sync";

      setUiState((prev) => ({
        ...prev,
        isRunning: true,
        isCompleted: false,
        stage: "sync",
        actionText: completionText,
        steps: createCompletedAnalysisSteps(),
        error: null,
      }));

      return new Promise<void>((resolve) => {
        settlePendingFinish();
        finishResolveRef.current = resolve;

        // Phòng trường hợp tab trình duyệt bị ẩn khiến requestAnimationFrame tạm dừng
        if (timeoutIdRef.current !== null) {
          clearTimeout(timeoutIdRef.current);
        }
        timeoutIdRef.current = setTimeout(() => {
          if (runIdRef.current !== activeRunId) return;
          stopScheduledWork();
          displayPercentRef.current = 100;
          lastCommittedDisplayRef.current = 100;
          phaseRef.current = "completed";
          setUiState((prev) => ({
            ...prev,
            isRunning: false,
            isCompleted: true,
            displayPercent: 100,
            displayIntPercent: 100,
            actionText: completionText,
            steps: createCompletedAnalysisSteps(),
          }));
          settlePendingFinish();
        }, FINISH_HIDDEN_TAB_TIMEOUT_MS + FINISH_HOLD_MS);

        if (rafIdRef.current === null) {
          lastFrameMsRef.current =
            typeof performance !== "undefined" ? performance.now() : Date.now();
          scheduleFrame();
        }
      });
    },
    [scheduleFrame, settlePendingFinish, stopScheduledWork]
  );

  const fail = useCallback(
    (errorMessage: string, actionText?: string) => {
      stopScheduledWork();
      settlePendingFinish();
      phaseRef.current = "error";
      const nextText = actionText || "Phân tích AI gặp lỗi.";
      currentTextRef.current = nextText;
      lastCommittedTextRef.current = nextText;

      setUiState((prev) => ({
        ...prev,
        isRunning: false,
        isCompleted: false,
        actionText: nextText,
        steps: markActiveStepError(prev.steps),
        error: errorMessage,
      }));
    },
    [settlePendingFinish, stopScheduledWork]
  );

  const reset = useCallback(() => {
    stopScheduledWork();
    settlePendingFinish();
    runIdRef.current += 1;
    phaseRef.current = "idle";
    targetPercentRef.current = 0;
    displayPercentRef.current = 0;
    lastCommittedDisplayRef.current = 0;
    serverAnchorRef.current = null;
    setUiState(INITIAL_STATE);
  }, [settlePendingFinish, stopScheduledWork]);

  useEffect(() => {
    return () => {
      runIdRef.current += 1;
      stopScheduledWork();
      settlePendingFinish();
    };
  }, [settlePendingFinish, stopScheduledWork]);

  return {
    ...uiState,
    start,
    advanceClip,
    reportServerProgress,
    finish,
    fail,
    reset,
  };
}
