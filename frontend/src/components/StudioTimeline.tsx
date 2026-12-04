"use client";

import React, { useState, useEffect, useRef, useMemo, useCallback } from "react";
import { Segment, TranscriptData, JoinedVideoClip } from "@/types";
import { formatTime, slugify, splitSegment } from "@/lib/utils";
import { computeScrubTime } from "@/lib/playbackSync";
import {
  MAX_MERGE_SELECTION,
  reconcileSelectedSegmentIds,
  getCheckedSegmentsInOrder,
  canMergeSelectedSegments,
  getTimelineMergeValidation,
  getSelectableSegmentIds,
  toggleAdjacentPairSegmentId,
} from "@/lib/mergeSelection";
import {
  Play,
  Pause,
  SkipBack,
  SkipForward,
  MousePointer,
  Undo2,
  Redo2,
  Scissors,
  Trash2,
  ZoomIn,
  ZoomOut,
  ArrowLeftRight,
  Plus,
  Link2,
  Film,
  Check,
  Combine,
  Loader2,
  X,
  Eye,
  EyeOff,
  Volume2,
  VolumeX,
} from "lucide-react";
import {
  buildWaveformBars,
  computeWaveformBarState,
  loadAudioTrackVisible,
  saveAudioTrackVisible,
} from "@/lib/audioWaveform";

interface StudioTimelineProps {
  segments: Segment[];
  currentTime: number;
  totalDuration: number;
  activeSegmentId?: string;
  isPlaying?: boolean;
  canUndo?: boolean;
  canRedo?: boolean;
  transcript?: TranscriptData;
  joinedVideos?: JoinedVideoClip[];
  volume?: number;
  isMuted?: boolean;
  isMergingSelectedClips?: boolean;
  checkedSegmentIds?: string[];
  onCheckedSegmentIdsChange?: (ids: string[]) => void;
  onUndo?: () => void;
  onRedo?: () => void;
  onTogglePlay?: () => void;
  onSeek: (time: number) => void;
  onSelectSegment: (id: string) => void;
  onUpdateSegments: (newSegments: Segment[]) => void;
  onMergeSelectedClips?: (selectedSegments: Segment[]) => Promise<boolean | void> | boolean | void;
  onVolumeChange?: (vol: number) => void;
  onToggleMute?: () => void;
  onOpenSegmentDetail?: (segment: Segment, index: number) => void;
}

export const StudioTimeline: React.FC<StudioTimelineProps> = ({
  segments,
  currentTime,
  totalDuration,
  activeSegmentId,
  isPlaying,
  canUndo = false,
  canRedo = false,
  transcript,
  joinedVideos = [],
  volume = 100,
  isMuted = false,
  isMergingSelectedClips = false,
  checkedSegmentIds: controlledCheckedIds,
  onCheckedSegmentIdsChange,
  onUndo,
  onRedo,
  onTogglePlay,
  onSeek,
  onSelectSegment,
  onUpdateSegments,
  onMergeSelectedClips,
  onToggleMute,
  onOpenSegmentDetail,
}) => {
  const [internalPlaying, setInternalPlaying] = useState(false);
  const playing = isPlaying !== undefined ? isPlaying : internalPlaying;
  const togglePlay = useCallback(() => {
    if (onTogglePlay) {
      onTogglePlay();
    } else {
      setInternalPlaying((prev) => !prev);
    }
  }, [onTogglePlay]);

  const [zoomLevel, setZoomLevel] = useState(100);
  const [isAudioTrackVisible, setIsAudioTrackVisible] = useState(true);

  useEffect(() => {
    setIsAudioTrackVisible(loadAudioTrackVisible());
  }, []);

  const handleToggleAudioTrack = useCallback(() => {
    setIsAudioTrackVisible((prev) => {
      const next = !prev;
      saveAudioTrackVisible(next);
      return next;
    });
  }, []);
  const [internalCheckedIds, setInternalCheckedIds] = useState<string[]>([]);
  const rawCheckedIds = controlledCheckedIds ?? internalCheckedIds;

  const updateCheckedIds = useCallback(
    (updater: string[] | ((prev: string[]) => string[])) => {
      if (onCheckedSegmentIdsChange) {
        const next = typeof updater === "function" ? updater(rawCheckedIds) : updater;
        onCheckedSegmentIdsChange(next);
      } else {
        setInternalCheckedIds(updater);
      }
    },
    [onCheckedSegmentIdsChange, rawCheckedIds]
  );

  const validCheckedIds = useMemo(
    () => reconcileSelectedSegmentIds(rawCheckedIds, segments),
    [rawCheckedIds, segments]
  );

  const canMergeChecked = canMergeSelectedSegments(validCheckedIds);
  const mergeValidation = useMemo(
    () => getTimelineMergeValidation(segments, validCheckedIds, joinedVideos),
    [segments, validCheckedIds, joinedVideos]
  );
  const selectableIds = useMemo(
    () => getSelectableSegmentIds(segments, validCheckedIds, joinedVideos),
    [segments, validCheckedIds, joinedVideos]
  );
  const hasActiveSelectionFilter = validCheckedIds.length > 0;

  const handleToggleCheck = useCallback(
    (segmentId: string) => {
      updateCheckedIds((prev) =>
        toggleAdjacentPairSegmentId(
          segments,
          reconcileSelectedSegmentIds(prev, segments),
          segmentId,
          joinedVideos
        )
      );
    },
    [segments, joinedVideos, updateCheckedIds]
  );

  const handleMergeCheckedClick = useCallback(async () => {
    if (!onMergeSelectedClips || !canMergeChecked || isMergingSelectedClips) {
      return;
    }
    const chosen = getCheckedSegmentsInOrder(segments, validCheckedIds);
    const result = await onMergeSelectedClips(chosen);
    if (result !== false) {
      updateCheckedIds([]);
    }
  }, [onMergeSelectedClips, canMergeChecked, isMergingSelectedClips, segments, validCheckedIds, updateCheckedIds]);

  // Resizable timeline height (kéo lên kéo xuống)
  const [timelineHeight, setTimelineHeight] = useState<number>(() => {
    if (typeof window !== "undefined") {
      const saved = localStorage.getItem("autocut_timeline_height");
      if (saved) return Math.max(160, Math.min(500, parseInt(saved, 10)));
    }
    return 240;
  });
  const isResizingRef = useRef(false);

  const handleStartResize = (e: React.MouseEvent) => {
    e.preventDefault();
    isResizingRef.current = true;
    const startY = e.clientY;
    const startH = timelineHeight;

    const handleMouseMove = (ev: MouseEvent) => {
      if (!isResizingRef.current) return;
      const delta = startY - ev.clientY; // Kéo chuột lên trên -> timeline cao lên
      const nextH = Math.max(160, Math.min(500, startH + delta));
      setTimelineHeight(nextH);
    };

    const handleMouseUp = () => {
      isResizingRef.current = false;
      window.removeEventListener("mousemove", handleMouseMove);
      window.removeEventListener("mouseup", handleMouseUp);
      try {
        localStorage.setItem("autocut_timeline_height", timelineHeight.toString());
      } catch {
        // ignore storage error
      }
    };

    window.addEventListener("mousemove", handleMouseMove);
    window.addEventListener("mouseup", handleMouseUp);
  };

  // Scrubbing & Hover preview states
  const [isScrubbing, setIsScrubbing] = useState(false);
  const timelineContainerRef = useRef<HTMLDivElement>(null);

  // Keyboard shortcut listener
  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      const activeEl = document.activeElement;
      const isInput =
        activeEl?.tagName === "INPUT" ||
        activeEl?.tagName === "TEXTAREA" ||
        (activeEl as HTMLElement)?.isContentEditable;

      if (isInput) return;

      if (e.code === "Space") {
        e.preventDefault();
        togglePlay();
      } else if (e.code === "ArrowLeft") {
        e.preventDefault();
        onSeek(Math.max(0, currentTime - (e.shiftKey ? 10 : 2)));
      } else if (e.code === "ArrowRight") {
        e.preventDefault();
        onSeek(Math.min(totalDuration, currentTime + (e.shiftKey ? 10 : 2)));
      } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "z") {
        e.preventDefault();
        if (e.shiftKey) {
          if (onRedo && canRedo) onRedo();
        } else {
          if (onUndo && canUndo) onUndo();
        }
      } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "y") {
        e.preventDefault();
        if (onRedo && canRedo) onRedo();
      }
    };

    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [togglePlay, currentTime, totalDuration, onSeek, onUndo, onRedo, canUndo, canRedo]);

  const getTargetTimeFromPointer = (clientX: number): number => {
    const el = timelineContainerRef.current;
    if (!el) return currentTime;
    const rect = el.getBoundingClientRect();
    const padRight = typeof window !== "undefined" ? parseFloat(window.getComputedStyle(el).paddingRight) || 0 : 0;
    return computeScrubTime(clientX, rect.left, rect.width, padRight, totalDuration);
  };

  const handlePointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    if (e.button !== 0 || !timelineContainerRef.current) return;
    setIsScrubbing(true);
    const targetTime = getTargetTimeFromPointer(e.clientX);
    onSeek(targetTime);

    const targetSeg = segments.find((s) => targetTime >= s.start && targetTime <= s.end);
    if (targetSeg) {
      onSelectSegment(targetSeg.id);
    }

    try {
      (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    } catch {
      // ignore
    }
  };

  const handlePointerMove = (e: React.PointerEvent<HTMLDivElement>) => {
    if (!isScrubbing || !timelineContainerRef.current) return;
    const targetTime = getTargetTimeFromPointer(e.clientX);
    onSeek(targetTime);
    const targetSeg = segments.find((s) => targetTime >= s.start && targetTime <= s.end);
    if (targetSeg) {
      onSelectSegment(targetSeg.id);
    }
  };

  const handlePointerUp = (e: React.PointerEvent<HTMLDivElement>) => {
    if (isScrubbing) {
      setIsScrubbing(false);
      try {
        (e.currentTarget as HTMLElement).releasePointerCapture(e.pointerId);
      } catch {
        // ignore
      }
    }
  };

  const handlePrevSegment = () => {
    const curIdx = segments.findIndex((s) => s.id === activeSegmentId);
    if (curIdx > 0) {
      const prev = segments[curIdx - 1];
      onSelectSegment(prev.id);
      onSeek(prev.start);
    } else {
      onSeek(0);
    }
  };

  const handleNextSegment = () => {
    const curIdx = segments.findIndex((s) => s.id === activeSegmentId);
    if (curIdx >= 0 && curIdx < segments.length - 1) {
      const next = segments[curIdx + 1];
      onSelectSegment(next.id);
      onSeek(next.start);
    }
  };

  // Split Segment at Current Playhead Position
  const handleSplitAtPlayhead = () => {
    const splitTime = Number(currentTime.toFixed(1));
    const targetIdx = segments.findIndex(
      (s) => splitTime > s.start + 1.0 && splitTime < s.end - 1.0
    );

    if (targetIdx === -1) {
      return;
    }

    const orig = segments[targetIdx];
    const [seg1, seg2] = splitSegment(orig, splitTime);

    const newSegments = [...segments];
    newSegments.splice(targetIdx, 1, seg1, seg2);
    onUpdateSegments(newSegments);
    onSelectSegment(seg2.id);
  };

  // Delete currently selected segment (Trash Tool)
  const handleDeleteActive = () => {
    if (!activeSegmentId) return;
    if (segments.length <= 1) {
      return;
    }
    const segToDelete = segments.find((s) => s.id === activeSegmentId);
    const filtered = segments.filter((s) => s.id !== activeSegmentId);
    onUpdateSegments(filtered);
    if (filtered.length > 0) {
      // Chọn phân đoạn kế tiếp hoặc phân đoạn đầu tiên còn lại và tua đến đó
      const remainingTarget =
        filtered.find((s) => s.start >= (segToDelete?.end || 0)) || filtered[0];
      onSelectSegment(remainingTarget.id);
      onSeek(remainingTarget.start);
    }
  };

  // Tính toán các khoảng trống đã xóa giữa các phân đoạn để hiển thị trực quan trên Timeline
  const deletedGaps = useMemo(() => {
    if (!segments || segments.length === 0) return [];
    const gaps: { start: number; end: number; duration: number; leftPct: number; widthPct: number }[] = [];
    const sorted = [...segments].sort((a, b) => a.start - b.start);
    const totalDur = Math.max(1, totalDuration);

    // 1. Khoảng trống trước phân đoạn đầu tiên (nếu phân đoạn đầu bị xóa, start > 0.5s)
    if (sorted[0].start > 0.5) {
      const gStart = 0;
      const gEnd = sorted[0].start;
      const gDur = gEnd - gStart;
      gaps.push({
        start: gStart,
        end: gEnd,
        duration: gDur,
        leftPct: 0,
        widthPct: (gDur / totalDur) * 100,
      });
    }

    // 2. Khoảng trống giữa các phân đoạn liền kề (đoạn đã bị xóa)
    for (let i = 0; i < sorted.length - 1; i++) {
      const cur = sorted[i];
      const next = sorted[i + 1];
      const gapDur = next.start - cur.end;
      if (gapDur > 0.4) {
        gaps.push({
          start: cur.end,
          end: next.start,
          duration: gapDur,
          leftPct: (cur.end / totalDur) * 100,
          widthPct: (gapDur / totalDur) * 100,
        });
      }
    }

    // 3. Khoảng trống sau phân đoạn cuối cùng (nếu phân đoạn cuối bị xóa, end < totalDur - 0.5s)
    const lastSeg = sorted[sorted.length - 1];
    if (totalDur - lastSeg.end > 0.5) {
      const gStart = lastSeg.end;
      const gEnd = totalDur;
      const gDur = gEnd - gStart;
      gaps.push({
        start: gStart,
        end: gEnd,
        duration: gDur,
        leftPct: (gStart / totalDur) * 100,
        widthPct: (gDur / totalDur) * 100,
      });
    }

    return gaps;
  }, [segments, totalDuration]);

  // Biên độ sóng âm theo mật độ lời thoại từ transcript và trạng thái phát
  const waveformBars = useMemo(
    () =>
      buildWaveformBars({
        count: 96,
        duration: totalDuration,
        transcript,
      }),
    [totalDuration, transcript]
  );

  const isAudioEffectivelyMuted = isMuted || volume <= 0;

  // Generate ruler markers: 00:00, 00:53, 01:47, 02:40, 03:34, 04:27, 05:21, 06:14...
  const rulerTicks = useMemo(() => {
    const stepSec = Math.max(30, Math.round(totalDuration / 10));
    const ticks: { sec: number; label: string; ratio: number }[] = [];
    for (let t = 0; t <= totalDuration; t += stepSec) {
      ticks.push({
        sec: t,
        label: formatTime(t),
        ratio: (t / Math.max(1, totalDuration)) * 100,
      });
    }
    return ticks;
  }, [totalDuration]);

  // Position of red playhead line
  const playheadPercent = (currentTime / Math.max(1, totalDuration)) * 100;

  const effectiveTimelineHeight = isAudioTrackVisible
    ? timelineHeight
    : Math.max(168, timelineHeight - 64);

  return (
    <div
      style={{ height: `${effectiveTimelineHeight}px` }}
      className="bg-white/75 dark:bg-black/60 backdrop-blur-md border-t border-slate-200/80 dark:border-white/10 shrink-0 select-none flex flex-col z-20 text-slate-800 dark:text-slate-100 shadow-[0_-1px_3px_rgba(0,0,0,0.02)] relative transition-[height,background-color,border-color] duration-200 ease-out"
    >
      {/* Thanh kéo điều chỉnh độ cao Timeline (Kéo lên kéo xuống) */}
      <div
        onMouseDown={handleStartResize}
        className="w-full h-3.5 -top-1.5 absolute left-0 right-0 z-50 cursor-ns-resize group flex items-center justify-center hover:bg-indigo-500/15 active:bg-indigo-600 transition select-none"
        title="Kéo lên / kéo xuống để điều chỉnh độ cao của Timeline"
      >
        <div className="w-16 h-1 rounded-full bg-slate-300 dark:bg-white/20 group-hover:bg-indigo-600 transition shadow-xs flex items-center justify-center gap-1">
          <div className="w-1 h-1 rounded-full bg-white opacity-60" />
          <div className="w-1 h-1 rounded-full bg-white opacity-60" />
          <div className="w-1 h-1 rounded-full bg-white opacity-60" />
        </div>
      </div>

      {/* 1. Timeline Toolbar */}
      <div className="h-12 border-b border-slate-200/80 dark:border-white/10 px-4 flex items-center justify-between bg-white/60 dark:bg-black/40 backdrop-blur-sm shrink-0">
        {/* Left Toolbar Controls */}
        <div className="flex items-center gap-2 sm:gap-2.5">
          {/* Mouse pointer */}
          <button
            className="p-1.5 rounded-lg text-slate-600 dark:text-slate-300 hover:text-slate-900 dark:hover:text-white hover:bg-white/80 dark:hover:bg-white/10 transition"
            title="Con trỏ chọn"
          >
            <MousePointer className="w-4 h-4" />
          </button>

          {/* Undo */}
          <button
            onClick={onUndo}
            disabled={!canUndo}
            className={`p-1.5 rounded-lg transition ${
              canUndo
                ? "text-slate-600 dark:text-slate-300 hover:text-slate-900 dark:hover:text-white hover:bg-white/80 dark:hover:bg-white/10"
                : "text-slate-300 dark:text-slate-600 cursor-not-allowed"
            }`}
            title="Hoàn tác (Ctrl+Z)"
          >
            <Undo2 className="w-4 h-4" />
          </button>

          {/* Redo */}
          <button
            onClick={onRedo}
            disabled={!canRedo}
            className={`p-1.5 rounded-lg transition ${
              canRedo
                ? "text-slate-600 dark:text-slate-300 hover:text-slate-900 dark:hover:text-white hover:bg-white/80 dark:hover:bg-white/10"
                : "text-slate-300 dark:text-slate-600 cursor-not-allowed"
            }`}
            title="Làm lại (Ctrl+Y)"
          >
            <Redo2 className="w-4 h-4" />
          </button>

          {/* Split / Cắt */}
          <button
            onClick={handleSplitAtPlayhead}
            className="flex items-center gap-1.5 px-3 py-1.5 rounded-xl text-sm font-bold text-slate-700 dark:text-slate-200 hover:text-indigo-600 dark:hover:text-indigo-300 hover:bg-white/80 dark:hover:bg-white/10 border border-slate-200/80 dark:border-white/10 transition cursor-pointer"
            title="Tách phân đoạn tại con trỏ đỏ"
          >
            <Scissors className="w-4 h-4 text-indigo-600 dark:text-indigo-400" />
            <span>Cắt</span>
          </button>

          {/* Delete active segment */}
          <button
            onClick={handleDeleteActive}
            className="p-1.5 rounded-lg text-slate-500 hover:text-rose-600 hover:bg-rose-50 dark:hover:bg-rose-950/30 transition cursor-pointer"
            title="Xóa phân đoạn đang chọn"
          >
            <Trash2 className="w-4 h-4" />
          </button>

          {/* Gộp các phân đoạn liền kề đã tích ngay trên track Nội dung */}
          <div className="flex items-center gap-1">
            <button
              type="button"
              onClick={handleMergeCheckedClick}
              disabled={!canMergeChecked || isMergingSelectedClips}
              className={`flex items-center gap-1.5 px-3 py-1.5 rounded-xl text-sm font-bold border transition ${
                canMergeChecked && !isMergingSelectedClips
                  ? mergeValidation.ok
                    ? "bg-indigo-600 hover:bg-indigo-700 text-white border-indigo-600 shadow-xs cursor-pointer"
                    : "bg-amber-50 dark:bg-amber-950/40 hover:bg-amber-100 text-amber-700 dark:text-amber-300 border-amber-300 dark:border-amber-700 shadow-2xs cursor-pointer"
                  : "bg-slate-100 dark:bg-white/5 text-slate-400 dark:text-slate-500 border-slate-200/80 dark:border-white/10 cursor-not-allowed"
              }`}
              title={
                canMergeChecked
                  ? mergeValidation.ok
                    ? `Gộp ${validCheckedIds.length} phân đoạn đã tích thành 1 đoạn trên track Nội dung`
                    : mergeValidation.reason
                  : `Tích chọn ${MAX_MERGE_SELECTION} phân đoạn liền kề bên dưới để gộp trên timeline`
              }
            >
              {isMergingSelectedClips ? (
                <Loader2 className="w-4 h-4 animate-spin" />
              ) : (
                <Combine className="w-4 h-4" />
              )}
              <span>
                {isMergingSelectedClips
                  ? "Đang gộp..."
                  : validCheckedIds.length > 0
                  ? `Gộp (${validCheckedIds.length}/${MAX_MERGE_SELECTION})`
                  : "Gộp"}
              </span>
            </button>
            {validCheckedIds.length > 0 && !isMergingSelectedClips && (
              <button
                type="button"
                onClick={() => updateCheckedIds([])}
                className="p-1 rounded-lg text-slate-400 hover:text-slate-700 dark:hover:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 transition cursor-pointer"
                title="Bỏ tích tất cả"
              >
                <X className="w-3.5 h-3.5" />
              </button>
            )}
          </div>

          <div className="w-[1px] h-4 bg-slate-200 mx-1" />

          {/* Prev */}
          <button
            onClick={handlePrevSegment}
            className="p-1.5 rounded-lg text-slate-600 hover:text-slate-900 hover:bg-slate-100 transition"
            title="Phân đoạn trước"
          >
            <SkipBack className="w-4 h-4" />
          </button>

          {/* Big Indigo Play Button in Center */}
          <button
            onClick={togglePlay}
            className="w-9 h-9 rounded-full bg-indigo-600 hover:bg-indigo-700 text-white flex items-center justify-center shadow-xs transition transform hover:scale-105 active:scale-95"
            title={playing ? "Tạm dừng (Space)" : "Phát (Space)"}
          >
            {playing ? (
              <Pause className="w-4 h-4 fill-current" />
            ) : (
              <Play className="w-4 h-4 fill-current ml-0.5" />
            )}
          </button>

          {/* Next */}
          <button
            onClick={handleNextSegment}
            className="p-1.5 rounded-lg text-slate-600 hover:text-slate-900 hover:bg-slate-100 transition"
            title="Phân đoạn kế tiếp"
          >
            <SkipForward className="w-4 h-4" />
          </button>

          {/* Chuyển video button */}
          {(() => {
            const currentClipIdx =
              joinedVideos && joinedVideos.length > 0
                ? joinedVideos.findIndex(
                    (v) => currentTime >= v.startOffset && currentTime < v.endOffset
                  )
                : -1;
            const safeClipIdx = currentClipIdx >= 0 ? currentClipIdx : 0;
            const nextClipIdx =
              joinedVideos && joinedVideos.length > 1
                ? (safeClipIdx + 1) % joinedVideos.length
                : 0;
            const nextClip = joinedVideos && joinedVideos.length > 0 ? joinedVideos[nextClipIdx] : null;

            const handleCycleVideo = () => {
              if (joinedVideos && joinedVideos.length > 1 && nextClip) {
                onSeek(nextClip.startOffset);
              } else {
                onSeek(0);
              }
            };

            return (
              <button
                onClick={handleCycleVideo}
                className="flex items-center gap-1.5 px-3 py-1.5 rounded-xl text-sm font-semibold text-slate-700 dark:text-slate-200 hover:text-indigo-600 dark:hover:text-indigo-400 hover:bg-slate-100 dark:hover:bg-white/10 transition ml-1 cursor-pointer"
                title={
                  joinedVideos && joinedVideos.length > 1 && nextClip
                    ? `Chuyển sang Video ${nextClipIdx + 1}/${joinedVideos.length}: ${nextClip.title} (${formatTime(nextClip.duration)})`
                    : "Phát lại từ đầu video (00:00)"
                }
              >
                <ArrowLeftRight className="w-4 h-4 text-indigo-600 dark:text-indigo-400" />
                <span className="hidden sm:inline">
                  {joinedVideos && joinedVideos.length > 1
                    ? `Chuyển video (${safeClipIdx + 1}/${joinedVideos.length})`
                    : "Chuyển video"}
                </span>
              </button>
            );
          })()}
        </div>

        {/* Right Toolbar Controls: Zoom & + Công cụ */}
        <div className="flex items-center gap-3">
          {/* Zoom Controls */}
          <div className="flex items-center gap-1.5 text-xs text-slate-500">
            <button
              onClick={() => setZoomLevel(Math.max(100, zoomLevel - 25))}
              className="p-1 hover:text-slate-900 transition"
              title="Thu nhỏ timeline"
            >
              <ZoomOut className="w-4 h-4" />
            </button>
            <input
              type="range"
              min="100"
              max="250"
              value={zoomLevel}
              onChange={(e) => setZoomLevel(Number(e.target.value))}
              className="w-20 h-1 bg-slate-200 rounded appearance-none accent-indigo-600 cursor-pointer"
            />
            <button
              onClick={() => setZoomLevel(Math.min(250, zoomLevel + 25))}
              className="p-1 hover:text-slate-900 transition"
              title="Phóng to timeline"
            >
              <ZoomIn className="w-4 h-4" />
            </button>
          </div>

          {/* Nút bật/tắt track Âm thanh */}
          <button
            type="button"
            onClick={handleToggleAudioTrack}
            aria-expanded={isAudioTrackVisible}
            aria-pressed={isAudioTrackVisible}
            className={`flex items-center gap-1.5 px-3 py-1.5 rounded-xl border text-sm font-semibold shadow-2xs transition cursor-pointer ${
              isAudioTrackVisible
                ? "border-emerald-200 dark:border-emerald-800/70 bg-emerald-50/90 dark:bg-emerald-950/50 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-100/80 dark:hover:bg-emerald-900/50"
                : "border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-600 dark:text-slate-300"
            }`}
            title={
              isAudioTrackVisible
                ? "Ẩn track âm thanh khỏi timeline"
                : "Hiện track âm thanh trên timeline"
            }
          >
            {isAudioTrackVisible ? (
              <Eye className="w-4 h-4 shrink-0" />
            ) : (
              <EyeOff className="w-4 h-4 shrink-0" />
            )}
            <span>Âm thanh</span>
          </button>

          {/* Nút "+ Công cụ" */}
          <button
            className="flex items-center gap-1.5 px-3 py-1.5 rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 text-sm font-semibold shadow-2xs transition"
            title="Thêm công cụ biên tập"
          >
            <Plus className="w-4 h-4" />
            <span>Công cụ</span>
          </button>
        </div>
      </div>

      {/* 2. Multi-Track Timeline Canvas with Red Playhead */}
      <div className="flex bg-white/40 dark:bg-black/30 overflow-x-auto overflow-y-auto relative flex-1 min-h-0">
        {/* Left Track Names: "Nội dung" and "Âm thanh" */}
        <div className="min-w-36 w-auto bg-white/60 dark:bg-black/40 backdrop-blur-xs shrink-0 flex flex-col select-none z-20 pl-3 pr-2 border-r border-slate-200/80 dark:border-white/10 sticky left-0 text-slate-800 dark:text-slate-100">
          {/* Ruler space */}
          <div className="h-8" />

          {/* Video Sequence Strip Label */}
          {joinedVideos && joinedVideos.length > 1 && (
            <div className="min-h-6 py-0.5 flex items-center text-[11px] font-bold text-emerald-700 dark:text-emerald-400 whitespace-nowrap">
              Ghép ({joinedVideos.length} video)
            </div>
          )}

          {/* Track 1 Label: Nội dung */}
          <div className="h-20 flex items-center text-sm font-bold text-slate-800 dark:text-slate-100">
            Nội dung
          </div>

          {/* Track 2 Label: Âm thanh (có nút tắt tiếng & ẩn nhanh) */}
          <div
            aria-hidden={!isAudioTrackVisible}
            className={`flex items-center justify-between gap-1 text-xs font-bold text-slate-800 dark:text-slate-100 transition-all duration-200 ease-out overflow-hidden ${
              isAudioTrackVisible ? "h-16 opacity-100" : "h-0 opacity-0 pointer-events-none"
            }`}
          >
            <span className="whitespace-nowrap text-sm">Âm thanh</span>
            <div className="flex items-center gap-0.5 shrink-0">
              {onToggleMute && (
                <button
                  type="button"
                  tabIndex={isAudioTrackVisible ? 0 : -1}
                  onClick={onToggleMute}
                  className={`p-1 rounded-md transition cursor-pointer ${
                    isAudioEffectivelyMuted
                      ? "text-rose-600 dark:text-rose-400 bg-rose-50 dark:bg-rose-950/50 hover:bg-rose-100"
                      : "text-emerald-600 dark:text-emerald-400 hover:bg-emerald-50 dark:hover:bg-emerald-950/40"
                  }`}
                  title={isAudioEffectivelyMuted ? "Bật tiếng video" : "Tắt tiếng video"}
                >
                  {isAudioEffectivelyMuted ? (
                    <VolumeX className="w-3.5 h-3.5" />
                  ) : (
                    <Volume2 className="w-3.5 h-3.5" />
                  )}
                </button>
              )}
              <button
                type="button"
                tabIndex={isAudioTrackVisible ? 0 : -1}
                onClick={handleToggleAudioTrack}
                className="p-1 rounded-md text-slate-400 hover:text-slate-700 dark:hover:text-slate-200 hover:bg-slate-100 dark:hover:bg-white/10 transition cursor-pointer"
                title="Ẩn track âm thanh"
              >
                <EyeOff className="w-3.5 h-3.5" />
              </button>
            </div>
          </div>
        </div>

        {/* Right Interactive Track Area */}
        <div
          ref={timelineContainerRef}
          onPointerDown={handlePointerDown}
          onPointerMove={handlePointerMove}
          onPointerUp={handlePointerUp}
          onPointerCancel={handlePointerUp}
          style={{ minWidth: `${Math.max(100, zoomLevel)}%` }}
          className={`flex-1 flex flex-col select-none pr-6 ${
            isScrubbing ? "cursor-ew-resize" : "cursor-pointer"
          }`}
        >
          <div className="relative flex-1 flex flex-col">
          {/* Top Ruler Bar */}
          <div className="h-8 relative text-xs font-mono font-medium text-slate-500 dark:text-slate-400 flex items-center overflow-hidden border-b border-slate-200/80 dark:border-white/10">
            {rulerTicks.map((tick, i) => (
              <div
                key={i}
                style={{ left: `${tick.ratio}%` }}
                className="absolute top-0 bottom-0 pl-1 flex items-center pointer-events-none"
              >
                <span>{tick.label}</span>
              </div>
            ))}
          </div>

          {/* Thanh hiển thị các Video Nối Tiếp (Video Sequence Strip) */}
          {joinedVideos && joinedVideos.length > 1 && (
            <div className="h-6 relative w-full border-b border-slate-100 dark:border-white/10 bg-slate-50/70 dark:bg-black/30 flex items-center overflow-hidden">
              {joinedVideos.map((v, vIdx) => {
                const leftPct = (v.startOffset / Math.max(1, totalDuration)) * 100;
                const widthPct = Math.min(
                  100 - leftPct,
                  ((v.endOffset - v.startOffset) / Math.max(1, totalDuration)) * 100
                );
                const isSecond = vIdx > 0;
                const isCurrentClip = currentTime >= v.startOffset && currentTime < v.endOffset;

                return (
                  <div
                    key={v.id || `joined_${vIdx}`}
                    onPointerDown={(e) => e.stopPropagation()}
                    onClick={() => onSeek(v.startOffset)}
                    style={{ left: `${leftPct}%`, width: `${widthPct}%` }}
                    className={`absolute top-0.5 bottom-0.5 px-2 rounded-md text-[11px] font-bold flex items-center gap-1.5 border truncate shadow-2xs cursor-pointer hover:brightness-95 active:scale-[0.99] transition-all select-none ${
                      isCurrentClip
                        ? isSecond
                          ? "bg-emerald-200 dark:bg-emerald-800 border-emerald-500 dark:border-emerald-400 text-emerald-950 dark:text-emerald-100 ring-2 ring-emerald-400/80 z-10 font-black shadow-xs"
                          : "bg-indigo-200 dark:bg-indigo-800 border-indigo-500 dark:border-indigo-400 text-indigo-950 dark:text-indigo-100 ring-2 ring-indigo-400/80 z-10 font-black shadow-xs"
                        : isSecond
                        ? "bg-emerald-100 dark:bg-emerald-950/60 border-emerald-300 dark:border-emerald-800 text-emerald-800 dark:text-emerald-300 hover:bg-emerald-200/80 z-0"
                        : "bg-indigo-100 dark:bg-indigo-950/60 border-indigo-200 dark:border-indigo-800 text-indigo-800 dark:text-indigo-300 hover:bg-indigo-200/80 z-0"
                    }`}
                    title={`Video ${vIdx + 1}: ${v.title} (${formatTime(v.duration)}) - Nhấp để chuyển ngay tới video này`}
                  >
                    {isSecond ? (
                      <Link2 className="w-3 h-3 text-emerald-600 dark:text-emerald-400 shrink-0" />
                    ) : (
                      <Film className="w-3 h-3 text-indigo-600 dark:text-indigo-400 shrink-0" />
                    )}
                    <span className="truncate">
                      {isSecond ? `[Video ${vIdx + 1} • Nối tiếp] ` : `[Video 1 • Gốc] `}
                      {v.title}
                    </span>
                    <span className="font-mono text-[10px] ml-auto shrink-0 opacity-85">
                      {formatTime(v.duration)}
                    </span>
                  </div>
                );
              })}
            </div>
          )}

          {/* Track 1: Nội dung (Segment Clips in Lavender/Indigo Pastel or Emerald for Appended) */}
          <div className="h-20 relative w-full flex items-center">
            {/* Hiển thị trực quan các đoạn đã xóa (Tự động bỏ qua khi phát) */}
            {deletedGaps.map((gap, gIdx) => (
              <div
                key={`gap_${gIdx}`}
                style={{
                  left: `${gap.leftPct}%`,
                  width: `${gap.widthPct}%`,
                }}
                className="absolute top-1 bottom-1 px-0.5 z-0"
              >
                <div
                  onPointerDown={(e) => e.stopPropagation()}
                  onClick={(e) => {
                    e.stopPropagation();
                    onSeek(gap.end);
                  }}
                  className="w-full h-full rounded-xl border border-dashed border-rose-300 bg-[repeating-linear-gradient(45deg,#fff1f2,#fff1f2_10px,#ffe4e6_10px,#ffe4e6_20px)] flex flex-col items-center justify-center p-2 shadow-2xs select-none cursor-pointer group hover:border-rose-400 transition"
                  title={`Đoạn đã xóa (${formatTime(gap.duration)}): Từ ${formatTime(gap.start)} đến ${formatTime(gap.end)}. Trình phát sẽ tự động bỏ qua đoạn này.`}
                >
                  <span className="text-[11px] font-bold text-rose-700 bg-white/95 px-2 py-0.5 rounded shadow-2xs border border-rose-200/80 flex items-center gap-1">
                    <Scissors className="w-3 h-3 text-rose-600" />
                    <span>Đã xóa • Bỏ qua ({formatTime(gap.duration)})</span>
                  </span>
                  <span className="text-[10px] font-mono text-rose-500 mt-1 opacity-80 group-hover:opacity-100">
                    {formatTime(gap.start)} ➔ {formatTime(gap.end)}
                  </span>
                </div>
              </div>
            ))}

            {segments.map((seg, idx) => {
              const leftPct = (seg.start / Math.max(1, totalDuration)) * 100;
              const widthPct = Math.min(
                100 - leftPct,
                ((seg.end - seg.start) / Math.max(1, totalDuration)) * 100
              );
              const isSelected = activeSegmentId === seg.id;
              const isChecked = validCheckedIds.includes(seg.id);
              const isSelectable = selectableIds.has(seg.id);
              const isDimmedBySelection = hasActiveSelectionFilter && !isChecked && !isSelectable;
              const isAdjacentCandidate = hasActiveSelectionFilter && !isChecked && isSelectable;
              const isAppendedSeg = seg.isAppended || (seg.videoIndex && seg.videoIndex > 1);

              return (
                <div
                  key={seg.id}
                  style={{
                    left: `${leftPct}%`,
                    width: `${widthPct}%`,
                  }}
                  className="absolute top-1 bottom-1 px-0.5"
                >
                  <div
                    onClick={(e) => {
                      e.stopPropagation();
                      onSelectSegment(seg.id);
                    }}
                    onDoubleClick={(e) => {
                      e.stopPropagation();
                      onSelectSegment(seg.id);
                      if (onOpenSegmentDetail) {
                        onOpenSegmentDetail(seg, idx + 1);
                      }
                    }}
                    title={`#${idx + 1} ${seg.topic} (${formatTime(seg.end - seg.start)}) ${
                      isAppendedSeg ? "[Nối tiếp]" : ""
                    }${
                      isDimmedBySelection
                        ? validCheckedIds.length >= MAX_MERGE_SELECTION
                          ? " - Đã chọn đủ 2 phân đoạn liền kề"
                          : " - Không liền kề nên tạm khóa chọn gộp"
                        : " - Nhấp để tua tại chỗ • Nhấp đúp để xem chi tiết"
                    }`}
                    className={`w-full h-full rounded-xl border transition-all duration-150 flex flex-col justify-between p-2.5 cursor-pointer shadow-2xs overflow-hidden select-none ${
                      isChecked
                        ? "bg-amber-50 dark:bg-amber-950/50 border-amber-500 dark:border-amber-400 ring-2 ring-amber-400/70 z-10 shadow-xs"
                        : isDimmedBySelection
                        ? "bg-slate-900/15 dark:bg-black/75 border-slate-300/60 dark:border-slate-800 opacity-40 grayscale brightness-75 z-0"
                        : isAdjacentCandidate
                        ? "bg-emerald-50/90 dark:bg-emerald-950/60 border-emerald-400 dark:border-emerald-500 ring-2 ring-emerald-400/70 z-10 shadow-2xs"
                        : isSelected
                        ? isAppendedSeg
                          ? "bg-[#d1fae5] dark:bg-emerald-950/80 border-emerald-600 dark:border-emerald-500 ring-2 ring-emerald-300 dark:ring-emerald-700/60 z-10 shadow-xs"
                          : "bg-[#e0e7ff] dark:bg-indigo-950/80 border-indigo-500 dark:border-indigo-400 ring-2 ring-indigo-200 dark:ring-indigo-700/60 z-10 shadow-xs"
                        : isAppendedSeg
                        ? "bg-[#ecfdf5] dark:bg-emerald-950/50 border-emerald-300 dark:border-emerald-800 hover:border-emerald-500 dark:hover:border-emerald-600 z-0"
                        : "bg-[#eef2ff] dark:bg-indigo-950/40 border-indigo-200 dark:border-indigo-800/80 hover:border-indigo-400 dark:hover:border-indigo-600 z-0"
                    }`}
                  >
                    {/* Top Row: Checkbox + Title + Duration */}
                    <div className="flex items-center justify-between gap-1.5 min-w-0">
                      <div className="flex items-center gap-1.5 min-w-0">
                        <button
                          type="button"
                          role="checkbox"
                          disabled={!isSelectable}
                          aria-checked={isChecked}
                          aria-disabled={!isSelectable}
                          tabIndex={isSelectable ? 0 : -1}
                          aria-label={`Tích chọn đoạn #${idx + 1}: ${seg.topic}`}
                          title={
                            isChecked
                              ? "Bỏ tích phân đoạn này"
                              : isDimmedBySelection
                              ? validCheckedIds.length >= MAX_MERGE_SELECTION
                                ? "Đã chọn đủ 2 phân đoạn liền kề"
                                : "Chỉ có thể chọn phân đoạn liền kề để gộp"
                              : "Tích chọn phân đoạn liền kề để gộp"
                          }
                          onPointerDown={(e) => e.stopPropagation()}
                          onClick={(e) => {
                            e.stopPropagation();
                            if (!isSelectable) return;
                            handleToggleCheck(seg.id);
                          }}
                          className={`w-4 h-4 rounded flex items-center justify-center border shrink-0 transition ${
                            isChecked
                              ? "bg-amber-500 border-amber-600 text-white shadow-2xs cursor-pointer"
                              : isDimmedBySelection
                              ? "invisible opacity-0 pointer-events-none cursor-not-allowed bg-slate-200 border-slate-300 text-transparent"
                              : "bg-white/95 dark:bg-slate-900/90 border-slate-400 dark:border-slate-500 hover:border-indigo-600 text-transparent cursor-pointer"
                          }`}
                        >
                          <Check className="w-3 h-3 stroke-[3]" />
                        </button>
                        <span
                          className={`text-sm font-bold truncate min-w-0 ${
                            isAppendedSeg ? "text-emerald-950 dark:text-emerald-200" : "text-slate-900 dark:text-slate-100"
                          }`}
                        >
                          #{idx + 1} {seg.topic}
                        </span>
                      </div>
                      <span
                        className={`text-xs font-mono font-bold ml-1 shrink-0 px-1.5 py-0.5 rounded shadow-2xs ${
                          isAppendedSeg
                            ? "text-emerald-800 dark:text-emerald-300 bg-white/90 dark:bg-slate-900/90 border border-emerald-200 dark:border-emerald-800"
                            : "text-indigo-700 dark:text-indigo-300 bg-white/80 dark:bg-slate-900/80 border border-indigo-100 dark:border-indigo-900"
                        }`}
                      >
                        {formatTime(seg.end - seg.start)}
                      </span>
                    </div>

                    {/* Bottom Row: Decorative Accent bar + optional slug / badge */}
                    <div className="flex items-center gap-2 mt-auto">
                      <div
                        className={`w-14 sm:w-20 h-1.5 rounded-full shrink-0 ${
                          isAppendedSeg ? "bg-emerald-500/80" : "bg-indigo-400/80"
                        }`}
                      />
                      {isAppendedSeg && (
                        <span className="text-[10px] font-bold uppercase tracking-wider text-emerald-800 dark:text-emerald-300 bg-emerald-200/80 dark:bg-emerald-900/80 px-1.5 py-0.5 rounded shrink-0">
                          Nối tiếp
                        </span>
                      )}
                      {seg.slug && seg.slug !== slugify(seg.topic) && (
                        <span className="text-[11px] font-mono text-slate-500 dark:text-slate-400 truncate min-w-0 opacity-80">
                          {seg.slug}
                        </span>
                      )}
                    </div>
                  </div>
                </div>
              );
            })}

            {/* Đường phân cách Seam Marker giữa các video nối tiếp */}
            {joinedVideos &&
              joinedVideos.slice(1).map((jv) => {
                const seamPct = (jv.startOffset / Math.max(1, totalDuration)) * 100;
                return (
                  <div
                    key={`seam_${jv.id}`}
                    style={{ left: `${seamPct}%` }}
                    className="absolute top-0 bottom-0 z-20 pointer-events-none flex flex-col items-center"
                  >
                    <div className="h-full border-r-2 border-dashed border-emerald-500 shadow-xs" />
                    <div className="-top-3.5 absolute bg-emerald-600 text-white text-[10px] font-bold px-2 py-0.5 rounded-full shadow-md flex items-center gap-1 whitespace-nowrap">
                      <Link2 className="w-2.5 h-2.5" />
                      <span>➔ Nối tiếp: {jv.title}</span>
                    </div>
                  </div>
                );
              })}
          </div>

          {/* Track 2: Âm thanh (Dynamic reactive waveform + smooth show/hide collapse) */}
          <div
            aria-hidden={!isAudioTrackVisible}
            className={`relative w-full flex items-center transition-all duration-200 ease-out overflow-hidden ${
              isAudioTrackVisible
                ? "h-16 py-1 opacity-100"
                : "h-0 py-0 opacity-0 pointer-events-none"
            }`}
          >
            <div
              className={`w-full h-full rounded-2xl border flex items-center justify-between px-3 gap-0.5 overflow-hidden relative transition-colors duration-200 ${
                isAudioEffectivelyMuted
                  ? "bg-slate-100/80 dark:bg-slate-900/50 border-slate-200/90 dark:border-white/10"
                  : playing
                  ? "bg-[#ecfdf5] dark:bg-emerald-950/50 border-emerald-300 dark:border-emerald-700/80 shadow-[inset_0_0_12px_rgba(16,185,129,0.12)]"
                  : "bg-[#ecfdf5] dark:bg-emerald-950/40 border-emerald-200/90 dark:border-emerald-800/60"
              }`}
            >
              {waveformBars.map((height, i) => {
                const barState = computeWaveformBarState({
                  barIndex: i,
                  barCount: waveformBars.length,
                  baseHeight: height,
                  currentTime,
                  totalDuration,
                  deletedGaps,
                  isPlaying: playing,
                  isMuted,
                  volume,
                  isVisible: isAudioTrackVisible,
                });

                const barStyle: React.CSSProperties & Record<string, string | number> = {
                  height: `${height}%`,
                  "--wave-scale": barState.scale,
                  "--wave-duration": `${barState.animationDurationMs}ms`,
                  "--wave-delay": `${barState.animationDelayMs}ms`,
                };

                const barColorClass = barState.isInDeletedGap
                  ? "bg-slate-300 dark:bg-slate-700 opacity-20"
                  : isAudioEffectivelyMuted
                  ? "bg-slate-400/75 dark:bg-slate-600/75"
                  : barState.isNearPlayhead
                  ? "bg-emerald-400 dark:bg-emerald-300 shadow-[0_0_8px_rgba(16,185,129,0.55)]"
                  : barState.isPlayed
                  ? "bg-[#10b981] dark:bg-emerald-400"
                  : "bg-emerald-400/60 dark:bg-emerald-600/65";

                return (
                  <div
                    key={i}
                    style={barStyle}
                    className={`w-1 rounded-full shrink-0 autocut-wave-bar transition-[transform,background-color,opacity] duration-200 ease-out ${
                      barState.isAnimating ? "autocut-wave-bar-active" : ""
                    } ${barColorClass}`}
                  />
                );
              })}

              {isAudioEffectivelyMuted && (
                <div className="pointer-events-none absolute right-2.5 top-1/2 -translate-y-1/2 px-2 py-0.5 rounded-full bg-white/90 dark:bg-slate-900/90 border border-slate-200 dark:border-white/10 text-[10px] font-semibold text-slate-600 dark:text-slate-300 flex items-center gap-1 shadow-2xs">
                  <VolumeX className="w-3 h-3 text-rose-500" />
                  <span>Đã tắt tiếng</span>
                </div>
              )}
            </div>
          </div>

          {/* RED PLAYHEAD LINE & TOP CIRCLE KNOB RUNNING THROUGH BOTH TRACKS */}
          <div
            style={{ left: `${playheadPercent}%` }}
            className="absolute top-0 bottom-0 pointer-events-none z-30 -ml-[1px] flex flex-col items-center"
          >
            {/* Red knob on ruler */}
            <div className="w-4 h-4 bg-[#ef4444] rounded-full shadow-md -mt-0.5 ring-2 ring-white" />
            {/* Red vertical needle line */}
            <div className="w-[2px] bg-[#ef4444] flex-1" />
          </div>
          </div>
        </div>
      </div>
    </div>
  );
};
