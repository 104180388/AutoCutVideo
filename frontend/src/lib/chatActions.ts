import type { JoinedVideoClip, Segment, Sentence } from "@/types";
import { getTimelineMergeValidation, mergeTimelineSegments } from "./mergeSelection.ts";
import { formatTime, recalculateParts, slugify, splitSegment } from "./utils.ts";

export const MIN_SEGMENT_DURATION_SEC = 1.0;
const CONTIGUOUS_GAP_TOLERANCE_SEC = 0.4;
const ACTION_BLOCK_REGEX = /```autocut-actions\s*([\s\S]*?)```/gi;
const UNCLOSED_ACTION_BLOCK_REGEX = /```autocut-actions[\s\S]*$/i;

export interface ChatSegmentContext {
  id: string;
  topic: string;
  start: number;
  end: number;
  videoIndex?: number;
}

export interface ChatSentenceContext {
  id: string;
  start: number;
  end: number;
  text: string;
}

export interface ChatVideoContext {
  videoTitle?: string;
  lesson?: string;
  totalDuration?: number;
  currentTime?: number;
  activeSegmentId?: string;
  segments?: ChatSegmentContext[];
  transcript?: ChatSentenceContext[];
}

export interface MergeSegmentsAction {
  type: "merge_segments";
  segmentIds: string[];
  fromIndex: number;
  toIndex: number;
  newTopic?: string;
}

export interface AdjustBoundaryAction {
  type: "adjust_boundary";
  segmentId: string;
  segmentIndex: number;
  edge: "start" | "end";
  deltaSeconds?: number;
  newTime?: number;
  syncNeighbor: boolean;
}

export interface SplitSegmentAction {
  type: "split_segment";
  segmentId: string;
  segmentIndex: number;
  splitTime: number;
  firstTopic?: string;
  secondTopic?: string;
}

export interface RenameSegmentAction {
  type: "rename_segment";
  segmentId: string;
  segmentIndex: number;
  newTopic: string;
}

export interface DeleteSegmentAction {
  type: "delete_segment";
  segmentId: string;
  segmentIndex: number;
}

export interface SeekAction {
  type: "seek";
  time: number;
  label?: string;
}

export type ChatTimelineAction =
  | MergeSegmentsAction
  | AdjustBoundaryAction
  | SplitSegmentAction
  | RenameSegmentAction
  | DeleteSegmentAction;

export interface ParsedChatActionsResult {
  cleanReply: string;
  actions: ChatTimelineAction[];
  seekActions: SeekAction[];
  rejectedReasons: string[];
  hasUnclosedActionBlock: boolean;
}

export interface ChatActionValidationOptions {
  totalDuration?: number;
  joinedVideos?: JoinedVideoClip[];
}

export interface ApplyChatActionsOptions extends ChatActionValidationOptions {
  sentences?: Sentence[];
}

export type ApplyChatActionsResult =
  | {
      ok: true;
      segments: Segment[];
      summary: string;
      primaryActionType: "merge" | "delete" | "update";
      focusSegmentId?: string;
    }
  | { ok: false; reason: string };

export interface ChatActionPreview {
  title: string;
  before: string;
  after: string;
}

export type ConfirmationIntent = "confirm" | "cancel" | "other";

const CONFIRM_PHRASES = new Set([
  "ok",
  "oke",
  "okay",
  "okie",
  "ok luôn",
  "ok luon",
  "ok đi",
  "ok di",
  "ừ",
  "ừm",
  "uh",
  "có",
  "đúng",
  "đúng rồi",
  "đồng ý",
  "dong y",
  "xác nhận",
  "xac nhan",
  "áp dụng",
  "ap dung",
  "thực hiện",
  "thuc hien",
  "thực hiện đi",
  "thuc hien di",
  "làm đi",
  "lam di",
  "làm luôn",
  "lam luon",
  "triển khai",
  "trien khai",
  "chốt",
  "chot",
  "được",
  "được đó",
  "duoc",
  "yes",
  "yep",
  "confirm",
  "apply",
  "do it",
]);

const CANCEL_PHRASES = new Set([
  "hủy",
  "huỷ",
  "huy",
  "hủy bỏ",
  "huy bo",
  "không",
  "khong",
  "không cần",
  "khong can",
  "thôi",
  "thoi",
  "bỏ qua",
  "bo qua",
  "dừng",
  "dừng lại",
  "cancel",
  "no",
  "skip",
  "stop",
]);

const VIETNAMESE_STOPWORDS = new Set([
  "la",
  "va",
  "cua",
  "cho",
  "voi",
  "nay",
  "doan",
  "phan",
  "video",
  "toi",
  "minh",
  "ban",
  "giup",
  "hay",
  "nhu",
  "the",
  "nao",
  "ve",
  "trong",
  "cac",
  "mot",
  "nhung",
  "duoc",
  "khong",
  "co",
  "gi",
  "tai",
  "sao",
  "khi",
  "thanh",
]);

function round1(value: number): number {
  return Number(value.toFixed(1));
}

function normalizeForSearch(text: string): string {
  return text
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "")
    .replace(/[đĐ]/g, "d")
    .toLowerCase();
}

function resolveSectionFolder(sectionNo: number, section: string): string {
  const clean = (section || "NoiDung").trim().replace(/\s+/g, "");
  if (/^\d{2}_/.test(clean)) {
    return clean;
  }
  return `${String(sectionNo || 1).padStart(2, "0")}_${clean || "NoiDung"}`;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function toFiniteNumber(value: unknown): number | undefined {
  if (typeof value === "number" && Number.isFinite(value)) return value;
  if (typeof value === "string" && value.trim() !== "") {
    const parsed = Number(value);
    if (Number.isFinite(parsed)) return parsed;
  }
  return undefined;
}

function toOptionalString(value: unknown): string | undefined {
  if (typeof value !== "string") return undefined;
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : undefined;
}

function toValidationSegment(seg: ChatSegmentContext, index: number): Segment {
  return {
    id: seg.id,
    section_no: 1,
    section: "01_NoiDung",
    topic_no: index + 1,
    topic: seg.topic,
    slug: slugify(seg.topic) || `segment-${index + 1}`,
    start_id: "",
    end_id: "",
    start: seg.start,
    end: seg.end,
    parts: [],
    videoIndex: seg.videoIndex,
  };
}

function resolveSegmentVideoIndex(seg: ChatSegmentContext, joinedVideos: JoinedVideoClip[] = []): number {
  if (typeof seg.videoIndex === "number" && seg.videoIndex > 0) {
    return seg.videoIndex - 1;
  }
  if (joinedVideos.length > 1) {
    const ordered = [...joinedVideos].sort((a, b) => a.startOffset - b.startOffset);
    const midpoint = (seg.start + seg.end) / 2;
    const idx = ordered.findIndex((clip, i) => {
      const isLast = i === ordered.length - 1;
      return midpoint >= clip.startOffset && (isLast ? midpoint <= clip.endOffset : midpoint < clip.endOffset);
    });
    if (idx >= 0) return idx;
  }
  return 0;
}

function isContiguousSameVideo(
  left: ChatSegmentContext,
  right: ChatSegmentContext,
  joinedVideos: JoinedVideoClip[]
): boolean {
  return (
    Math.abs(right.start - left.end) <= CONTIGUOUS_GAP_TOLERANCE_SEC &&
    resolveSegmentVideoIndex(left, joinedVideos) === resolveSegmentVideoIndex(right, joinedVideos)
  );
}

function resolveEffectiveDuration(segments: ChatSegmentContext[], totalDuration?: number): number {
  const maxSegEnd = segments.reduce((max, s) => Math.max(max, s.end), 0);
  if (typeof totalDuration === "number" && Number.isFinite(totalDuration) && totalDuration > 0) {
    return Math.max(totalDuration, maxSegEnd);
  }
  return maxSegEnd;
}

function resolveAdjustTargetTime(
  action: AdjustBoundaryAction,
  seg: ChatSegmentContext
): number | undefined {
  const currentEdge = action.edge === "start" ? seg.start : seg.end;
  if (typeof action.newTime === "number" && Number.isFinite(action.newTime)) {
    return round1(action.newTime);
  }
  if (typeof action.deltaSeconds === "number" && Number.isFinite(action.deltaSeconds)) {
    return round1(currentEdge + action.deltaSeconds);
  }
  return undefined;
}

function validateChatAction(
  action: ChatTimelineAction,
  segments: ChatSegmentContext[],
  options: ChatActionValidationOptions = {}
): { ok: true } | { ok: false; reason: string } {
  const joinedVideos = options.joinedVideos || [];
  const totalDuration = resolveEffectiveDuration(segments, options.totalDuration);

  switch (action.type) {
    case "merge_segments": {
      const validation = getTimelineMergeValidation(
        segments.map((s, idx) => toValidationSegment(s, idx)),
        action.segmentIds,
        joinedVideos
      );
      if (!validation.ok) return { ok: false, reason: validation.reason };
      if (validation.selectedSegments.length !== action.segmentIds.length) {
        return {
          ok: false,
          reason: "Một hoặc nhiều phân đoạn cần gộp đã thay đổi trên timeline. Hãy yêu cầu AI đề xuất lại.",
        };
      }
      return { ok: true };
    }

    case "adjust_boundary": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      if (idx === -1) {
        return { ok: false, reason: "Không tìm thấy phân đoạn cần điều chỉnh mốc thời gian." };
      }
      const seg = segments[idx];
      const currentEdge = action.edge === "start" ? seg.start : seg.end;
      const targetTime = resolveAdjustTargetTime(action, seg);
      if (targetTime === undefined) {
        return { ok: false, reason: "Thiếu mốc thời gian hoặc số giây điều chỉnh hợp lệ." };
      }
      if (targetTime < 0) {
        return {
          ok: false,
          reason: `Không thể dời mốc ${action.edge === "start" ? "bắt đầu" : "kết thúc"} của phân đoạn #${idx + 1} xuống nhỏ hơn 00:00.`,
        };
      }
      if (totalDuration > 0 && targetTime > totalDuration + 0.05) {
        return {
          ok: false,
          reason: `Mốc ${formatTime(targetTime)} vượt quá tổng thời lượng video (${formatTime(totalDuration)}).`,
        };
      }
      if (Math.abs(targetTime - currentEdge) < 0.05) {
        return {
          ok: false,
          reason: `Mốc thời gian mới của phân đoạn #${idx + 1} không thay đổi so với hiện tại.`,
        };
      }

      const nextStart = action.edge === "start" ? targetTime : seg.start;
      const nextEnd = action.edge === "end" ? targetTime : seg.end;
      if (nextEnd - nextStart < MIN_SEGMENT_DURATION_SEC) {
        return {
          ok: false,
          reason: `Phân đoạn #${idx + 1} sau khi chỉnh phải dài tối thiểu ${MIN_SEGMENT_DURATION_SEC} giây.`,
        };
      }

      if (action.edge === "end" && idx < segments.length - 1) {
        const nextSeg = segments[idx + 1];
        if (action.syncNeighbor && isContiguousSameVideo(seg, nextSeg, joinedVideos)) {
          if (nextSeg.end - targetTime < MIN_SEGMENT_DURATION_SEC) {
            return {
              ok: false,
              reason: `Phân đoạn liền sau (#${idx + 2}) sẽ bị ngắn dưới ${MIN_SEGMENT_DURATION_SEC} giây.`,
            };
          }
        } else if (targetTime > nextSeg.start) {
          return {
            ok: false,
            reason: `Mốc kết thúc mới (${formatTime(targetTime)}) bị chồng lấn lên phân đoạn #${idx + 2}.`,
          };
        }
      }

      if (action.edge === "start" && idx > 0) {
        const prevSeg = segments[idx - 1];
        if (action.syncNeighbor && isContiguousSameVideo(prevSeg, seg, joinedVideos)) {
          if (targetTime - prevSeg.start < MIN_SEGMENT_DURATION_SEC) {
            return {
              ok: false,
              reason: `Phân đoạn liền trước (#${idx}) sẽ bị ngắn dưới ${MIN_SEGMENT_DURATION_SEC} giây.`,
            };
          }
        } else if (targetTime < prevSeg.end) {
          return {
            ok: false,
            reason: `Mốc bắt đầu mới (${formatTime(targetTime)}) bị chồng lấn lên phân đoạn #${idx}.`,
          };
        }
      }

      return { ok: true };
    }

    case "split_segment": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      if (idx === -1) {
        return { ok: false, reason: "Không tìm thấy phân đoạn cần tách." };
      }
      const seg = segments[idx];
      if (
        action.splitTime <= seg.start + MIN_SEGMENT_DURATION_SEC ||
        action.splitTime >= seg.end - MIN_SEGMENT_DURATION_SEC
      ) {
        return {
          ok: false,
          reason: `Điểm tách (${formatTime(action.splitTime)}) quá sát ranh giới phân đoạn #${idx + 1}; mỗi phần sau khi tách phải dài hơn ${MIN_SEGMENT_DURATION_SEC} giây.`,
        };
      }
      return { ok: true };
    }

    case "rename_segment": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      if (idx === -1) {
        return { ok: false, reason: "Không tìm thấy phân đoạn cần đổi tên." };
      }
      if (!action.newTopic.trim()) {
        return { ok: false, reason: "Tiêu đề phân đoạn mới không được để trống." };
      }
      return { ok: true };
    }

    case "delete_segment": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      if (idx === -1) {
        return { ok: false, reason: "Không tìm thấy phân đoạn cần xóa." };
      }
      if (segments.length <= 1) {
        return { ok: false, reason: "Không thể xóa phân đoạn duy nhất còn lại trên timeline." };
      }
      return { ok: true };
    }
  }
}

function resolveSegmentByRaw(
  raw: Record<string, unknown>,
  segments: ChatSegmentContext[]
): { segment: ChatSegmentContext; oneBasedIndex: number } | undefined {
  const rawId = toOptionalString(raw.segmentId);
  if (rawId) {
    const idx = segments.findIndex((s) => s.id === rawId);
    if (idx >= 0) return { segment: segments[idx], oneBasedIndex: idx + 1 };
  }
  const rawIdx = toFiniteNumber(raw.segmentIndex ?? raw.index);
  if (rawIdx !== undefined && Number.isInteger(rawIdx) && rawIdx >= 1 && rawIdx <= segments.length) {
    return { segment: segments[rawIdx - 1], oneBasedIndex: rawIdx };
  }
  return undefined;
}

function normalizeRawAction(
  raw: unknown,
  segments: ChatSegmentContext[],
  options: ChatActionValidationOptions
):
  | { kind: "action"; action: ChatTimelineAction }
  | { kind: "seek"; action: SeekAction }
  | { kind: "rejected"; reason: string }
  | null {
  if (!isRecord(raw) || typeof raw.type !== "string") return null;

  switch (raw.type) {
    case "merge_segments": {
      let targetSegments: ChatSegmentContext[] = [];
      let fromIndex = 0;
      let toIndex = 0;

      if (Array.isArray(raw.indices) || Array.isArray(raw.segmentIndices)) {
        const rawArr = (Array.isArray(raw.indices) ? raw.indices : raw.segmentIndices) as unknown[];
        const parsedIndices = rawArr
          .map((item) => toFiniteNumber(item))
          .filter((n): n is number => n !== undefined && Number.isInteger(n))
          .sort((a, b) => a - b);
        const uniqueIndices = Array.from(new Set(parsedIndices));
        if (uniqueIndices.length < 2) {
          return { kind: "rejected", reason: "Cần chọn ít nhất 2 phân đoạn để gộp." };
        }
        if (uniqueIndices[0] < 1 || uniqueIndices[uniqueIndices.length - 1] > segments.length) {
          return {
            kind: "rejected",
            reason: `Chỉ số phân đoạn cần gộp nằm ngoài phạm vi 1..${segments.length}.`,
          };
        }
        targetSegments = uniqueIndices.map((idx) => segments[idx - 1]);
        fromIndex = uniqueIndices[0];
        toIndex = uniqueIndices[uniqueIndices.length - 1];
      } else {
        const rawFrom = toFiniteNumber(raw.fromIndex);
        const rawTo = toFiniteNumber(raw.toIndex);
        if (
          rawFrom === undefined ||
          rawTo === undefined ||
          !Number.isInteger(rawFrom) ||
          !Number.isInteger(rawTo) ||
          rawFrom < 1 ||
          rawTo > segments.length ||
          rawFrom >= rawTo
        ) {
          return {
            kind: "rejected",
            reason: `Khoảng phân đoạn gộp không hợp lệ (hiện có ${segments.length} phân đoạn).`,
          };
        }
        fromIndex = rawFrom;
        toIndex = rawTo;
        targetSegments = segments.slice(fromIndex - 1, toIndex);
      }

      const action: MergeSegmentsAction = {
        type: "merge_segments",
        segmentIds: targetSegments.map((s) => s.id),
        fromIndex,
        toIndex,
        newTopic: toOptionalString(raw.newTopic),
      };
      const check = validateChatAction(action, segments, options);
      return check.ok ? { kind: "action", action } : { kind: "rejected", reason: check.reason };
    }

    case "adjust_boundary": {
      const target = resolveSegmentByRaw(raw, segments);
      if (!target) {
        return { kind: "rejected", reason: "Không xác định được phân đoạn cần chỉnh mốc thời gian." };
      }
      const edge = raw.edge === "start" || raw.edge === "end" ? raw.edge : undefined;
      if (!edge) {
        return { kind: "rejected", reason: "Thiếu ranh giới cần chỉnh (start hoặc end)." };
      }
      const deltaSeconds = toFiniteNumber(raw.deltaSeconds);
      const newTime = toFiniteNumber(raw.newTime);
      const syncNeighbor = raw.syncNeighbor !== false;
      const action: AdjustBoundaryAction = {
        type: "adjust_boundary",
        segmentId: target.segment.id,
        segmentIndex: target.oneBasedIndex,
        edge,
        deltaSeconds,
        newTime,
        syncNeighbor,
      };
      const check = validateChatAction(action, segments, options);
      return check.ok ? { kind: "action", action } : { kind: "rejected", reason: check.reason };
    }

    case "split_segment": {
      const target = resolveSegmentByRaw(raw, segments);
      if (!target) {
        return { kind: "rejected", reason: "Không xác định được phân đoạn cần tách." };
      }
      const splitTime = toFiniteNumber(raw.splitTime);
      if (splitTime === undefined) {
        return { kind: "rejected", reason: "Thiếu thời điểm tách hợp lệ." };
      }
      const action: SplitSegmentAction = {
        type: "split_segment",
        segmentId: target.segment.id,
        segmentIndex: target.oneBasedIndex,
        splitTime: round1(splitTime),
        firstTopic: toOptionalString(raw.firstTopic),
        secondTopic: toOptionalString(raw.secondTopic),
      };
      const check = validateChatAction(action, segments, options);
      return check.ok ? { kind: "action", action } : { kind: "rejected", reason: check.reason };
    }

    case "rename_segment": {
      const target = resolveSegmentByRaw(raw, segments);
      if (!target) {
        return { kind: "rejected", reason: "Không xác định được phân đoạn cần đổi tên." };
      }
      const newTopic = toOptionalString(raw.newTopic)?.slice(0, 160) || "";
      const action: RenameSegmentAction = {
        type: "rename_segment",
        segmentId: target.segment.id,
        segmentIndex: target.oneBasedIndex,
        newTopic,
      };
      const check = validateChatAction(action, segments, options);
      return check.ok ? { kind: "action", action } : { kind: "rejected", reason: check.reason };
    }

    case "delete_segment": {
      const target = resolveSegmentByRaw(raw, segments);
      if (!target) {
        return { kind: "rejected", reason: "Không xác định được phân đoạn cần xóa." };
      }
      const action: DeleteSegmentAction = {
        type: "delete_segment",
        segmentId: target.segment.id,
        segmentIndex: target.oneBasedIndex,
      };
      const check = validateChatAction(action, segments, options);
      return check.ok ? { kind: "action", action } : { kind: "rejected", reason: check.reason };
    }

    case "seek": {
      const time = toFiniteNumber(raw.time);
      if (time === undefined || time < 0) return null;
      const totalDuration = resolveEffectiveDuration(segments, options.totalDuration);
      const clamped = totalDuration > 0 ? Math.min(totalDuration, time) : time;
      return {
        kind: "seek",
        action: {
          type: "seek",
          time: round1(clamped),
          label: toOptionalString(raw.label),
        },
      };
    }

    default:
      return null;
  }
}

/**
 * Tách block ```autocut-actions``` khỏi câu trả lời của LLM và kiểm tra hợp lệ từng action.
 */
export function parseChatActionsResponse(
  rawReply: string,
  segments: ChatSegmentContext[],
  options: ChatActionValidationOptions = {}
): ParsedChatActionsResult {
  const actions: ChatTimelineAction[] = [];
  const seekActions: SeekAction[] = [];
  const rejectedReasons: string[] = [];

  const blocks: string[] = [];
  let cleanReply = rawReply.replace(ACTION_BLOCK_REGEX, (_full, body: string) => {
    blocks.push(body.trim());
    return "";
  });

  const hasUnclosedActionBlock = UNCLOSED_ACTION_BLOCK_REGEX.test(cleanReply);
  if (hasUnclosedActionBlock) {
    cleanReply = cleanReply.replace(UNCLOSED_ACTION_BLOCK_REGEX, "");
  }

  cleanReply = cleanReply.replace(/\n{3,}/g, "\n\n").trim();

  for (const block of blocks) {
    if (!block) continue;
    let parsed: unknown;
    try {
      parsed = JSON.parse(block);
    } catch {
      continue;
    }

    const items = Array.isArray(parsed) ? parsed : [parsed];
    for (const item of items) {
      const normalized = normalizeRawAction(item, segments, options);
      if (!normalized) continue;
      if (normalized.kind === "action") {
        actions.push(normalized.action);
      } else if (normalized.kind === "seek") {
        seekActions.push(normalized.action);
      } else {
        rejectedReasons.push(normalized.reason);
      }
    }
  }

  return {
    cleanReply,
    actions,
    seekActions,
    rejectedReasons,
    hasUnclosedActionBlock,
  };
}

/**
 * Phân loại tin nhắn ngắn khi đang có đề xuất hành động chờ xác nhận.
 */
export function classifyConfirmationIntent(text: string): ConfirmationIntent {
  const normalized = text
    .trim()
    .toLowerCase()
    .replace(/[.!?,~]+$/g, "")
    .replace(/\s+/g, " ")
    .trim();

  if (!normalized) return "other";
  if (CONFIRM_PHRASES.has(normalized)) return "confirm";
  if (CANCEL_PHRASES.has(normalized)) return "cancel";
  return "other";
}

function syncSentenceIds(seg: Segment, sentences?: Sentence[]): Segment {
  if (!sentences || sentences.length === 0) return seg;
  const byMidpoint = sentences.filter((s) => {
    const mid = (s.start + s.end) / 2;
    return mid >= seg.start && mid <= seg.end;
  });
  const matched =
    byMidpoint.length > 0
      ? byMidpoint
      : sentences.filter((s) => s.end > seg.start && s.start < seg.end);

  if (matched.length === 0) return seg;
  return {
    ...seg,
    start_id: matched[0].id,
    end_id: matched[matched.length - 1].id,
  };
}

function rebuildSegmentParts(seg: Segment, topicNo: number): Segment {
  const sectionFolder = resolveSectionFolder(seg.section_no, seg.section);
  const nextSlug = slugify(seg.topic) || seg.slug || `segment-${topicNo}`;
  return {
    ...seg,
    topic_no: topicNo,
    slug: nextSlug,
    parts: recalculateParts(seg.start, seg.end, sectionFolder, topicNo, nextSlug),
  };
}

function renumberSegments(segments: Segment[]): Segment[] {
  return segments.map((seg, idx) => ({
    ...seg,
    topic_no: idx + 1,
  }));
}

/**
 * Thực thi danh sách action đã được người dùng xác nhận trên bản sao bất biến của segments.
 */
export function applyChatActions(
  segments: Segment[],
  actions: ChatTimelineAction[],
  options: ApplyChatActionsOptions = {}
): ApplyChatActionsResult {
  if (!actions || actions.length === 0) {
    return { ok: false, reason: "Không có thao tác nào để áp dụng." };
  }

  const joinedVideos = options.joinedVideos || [];
  let working: Segment[] = segments.map((seg) => ({
    ...seg,
    parts: seg.parts.map((p) => ({ ...p })),
  }));
  let primaryActionType: "merge" | "delete" | "update" = "update";
  let focusSegmentId: string | undefined;
  const summaries: string[] = [];

  for (const action of actions) {
    const check = validateChatAction(action, working, options);
    if (!check.ok) {
      return { ok: false, reason: check.reason };
    }

    switch (action.type) {
      case "merge_segments": {
        const mergedRes = mergeTimelineSegments(working, action.segmentIds, joinedVideos);
        if (!mergedRes.ok) {
          return { ok: false, reason: mergedRes.reason };
        }
        working = mergedRes.segments;
        const mergedIdx = working.findIndex((s) => s.id === mergedRes.mergedSegment.id);
        if (mergedIdx >= 0 && action.newTopic) {
          working[mergedIdx] = rebuildSegmentParts(
            { ...working[mergedIdx], topic: action.newTopic },
            mergedIdx + 1
          );
        }
        const finalMerged = mergedIdx >= 0 ? working[mergedIdx] : mergedRes.mergedSegment;
        primaryActionType = "merge";
        focusSegmentId = finalMerged.id;
        summaries.push(
          `Đã gộp ${mergedRes.mergedCount} phân đoạn thành "${finalMerged.topic}" (${formatTime(finalMerged.start)} – ${formatTime(finalMerged.end)})`
        );
        break;
      }

      case "adjust_boundary": {
        const idx = working.findIndex((s) => s.id === action.segmentId);
        const seg = working[idx];
        const targetTime = resolveAdjustTargetTime(action, seg);
        if (targetTime === undefined) {
          return { ok: false, reason: "Không tính được mốc thời gian mới." };
        }

        const updatedSeg: Segment = syncSentenceIds(
          rebuildSegmentParts(
            {
              ...seg,
              start: action.edge === "start" ? targetTime : seg.start,
              end: action.edge === "end" ? targetTime : seg.end,
            },
            idx + 1
          ),
          options.sentences
        );
        working[idx] = updatedSeg;

        if (action.edge === "end" && idx < working.length - 1) {
          const nextSeg = working[idx + 1];
          if (action.syncNeighbor && isContiguousSameVideo(seg, nextSeg, joinedVideos)) {
            working[idx + 1] = syncSentenceIds(
              rebuildSegmentParts({ ...nextSeg, start: targetTime }, idx + 2),
              options.sentences
            );
          }
        } else if (action.edge === "start" && idx > 0) {
          const prevSeg = working[idx - 1];
          if (action.syncNeighbor && isContiguousSameVideo(prevSeg, seg, joinedVideos)) {
            working[idx - 1] = syncSentenceIds(
              rebuildSegmentParts({ ...prevSeg, end: targetTime }, idx),
              options.sentences
            );
          }
        }

        focusSegmentId = updatedSeg.id;
        summaries.push(
          `Đã chỉnh mốc ${action.edge === "start" ? "bắt đầu" : "kết thúc"} phân đoạn #${idx + 1} thành ${formatTime(targetTime)}`
        );
        break;
      }

      case "split_segment": {
        const idx = working.findIndex((s) => s.id === action.segmentId);
        const orig = working[idx];
        const [rawSeg1, rawSeg2] = splitSegment(orig, action.splitTime);
        const seg1 = syncSentenceIds(
          action.firstTopic
            ? rebuildSegmentParts({ ...rawSeg1, topic: action.firstTopic }, idx + 1)
            : rawSeg1,
          options.sentences
        );
        const seg2 = syncSentenceIds(
          action.secondTopic
            ? rebuildSegmentParts({ ...rawSeg2, topic: action.secondTopic }, idx + 2)
            : rawSeg2,
          options.sentences
        );
        working.splice(idx, 1, seg1, seg2);
        working = renumberSegments(working);
        focusSegmentId = seg2.id;
        summaries.push(
          `Đã tách phân đoạn #${idx + 1} tại ${formatTime(action.splitTime)} thành "${seg1.topic}" và "${seg2.topic}"`
        );
        break;
      }

      case "rename_segment": {
        const idx = working.findIndex((s) => s.id === action.segmentId);
        const updated = rebuildSegmentParts(
          { ...working[idx], topic: action.newTopic.trim() },
          idx + 1
        );
        working[idx] = updated;
        focusSegmentId = updated.id;
        summaries.push(`Đã đổi tên phân đoạn #${idx + 1} thành "${updated.topic}"`);
        break;
      }

      case "delete_segment": {
        const idx = working.findIndex((s) => s.id === action.segmentId);
        const removed = working[idx];
        working.splice(idx, 1);
        working = renumberSegments(working);
        primaryActionType = "delete";
        focusSegmentId = working[Math.min(idx, working.length - 1)]?.id;
        summaries.push(`Đã xóa phân đoạn #${idx + 1} ("${removed.topic}")`);
        break;
      }
    }
  }

  return {
    ok: true,
    segments: working,
    summary: summaries.join("; "),
    primaryActionType,
    focusSegmentId,
  };
}

/**
 * Tạo mô tả Trước → Sau hiển thị trực quan trên thẻ xác nhận (Action Card).
 */
export function describeChatAction(
  action: ChatTimelineAction,
  segments: ChatSegmentContext[]
): ChatActionPreview {
  switch (action.type) {
    case "merge_segments": {
      const matched = action.segmentIds
        .map((id) => {
          const idx = segments.findIndex((s) => s.id === id);
          return idx >= 0 ? { seg: segments[idx], num: idx + 1 } : null;
        })
        .filter((item): item is { seg: ChatSegmentContext; num: number } => item !== null);

      if (matched.length < 2) {
        return {
          title: `Gộp phân đoạn #${action.fromIndex} – #${action.toIndex}`,
          before: "Các phân đoạn đã thay đổi trên timeline",
          after: "Cần đề xuất lại",
        };
      }

      const first = matched[0];
      const last = matched[matched.length - 1];
      const topic =
        action.newTopic ||
        matched
          .map((m) => m.seg.topic.trim())
          .filter(Boolean)
          .join(" & ");

      const titleLabel =
        matched.length === 2
          ? `Gộp phân đoạn #${first.num} & #${last.num}`
          : `Gộp phân đoạn #${first.num}–#${last.num}`;

      return {
        title: titleLabel,
        before: matched
          .map((m) => `#${m.num} (${formatTime(m.seg.start)}–${formatTime(m.seg.end)})`)
          .join(" + "),
        after: `#${first.num} (${formatTime(first.seg.start)}–${formatTime(last.seg.end)}) — "${topic}"`,
      };
    }

    case "adjust_boundary": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      const seg = idx >= 0 ? segments[idx] : undefined;
      if (!seg) {
        return {
          title: `Chỉnh mốc phân đoạn #${action.segmentIndex}`,
          before: "Phân đoạn không còn tồn tại",
          after: "Cần đề xuất lại",
        };
      }
      const targetTime = resolveAdjustTargetTime(action, seg) ?? (action.edge === "start" ? seg.start : seg.end);
      const nextStart = action.edge === "start" ? targetTime : seg.start;
      const nextEnd = action.edge === "end" ? targetTime : seg.end;
      const edgeLabel = action.edge === "start" ? "bắt đầu" : "kết thúc";
      return {
        title: `Chỉnh mốc ${edgeLabel} phân đoạn #${idx + 1}`,
        before: `#${idx + 1}: ${formatTime(seg.start)} – ${formatTime(seg.end)} ("${seg.topic}")`,
        after: `#${idx + 1}: ${formatTime(nextStart)} – ${formatTime(nextEnd)}${
          action.syncNeighbor ? " (tự đồng bộ đoạn liền kề)" : ""
        }`,
      };
    }

    case "split_segment": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      const seg = idx >= 0 ? segments[idx] : undefined;
      if (!seg) {
        return {
          title: `Tách phân đoạn #${action.segmentIndex}`,
          before: "Phân đoạn không còn tồn tại",
          after: "Cần đề xuất lại",
        };
      }
      const title1 = action.firstTopic || `${seg.topic} (Phần 1)`;
      const title2 = action.secondTopic || `${seg.topic} (Phần 2)`;
      return {
        title: `Tách phân đoạn #${idx + 1} tại ${formatTime(action.splitTime)}`,
        before: `#${idx + 1}: ${formatTime(seg.start)} – ${formatTime(seg.end)} ("${seg.topic}")`,
        after: `(${formatTime(seg.start)}–${formatTime(action.splitTime)}) "${title1}" + (${formatTime(action.splitTime)}–${formatTime(seg.end)}) "${title2}"`,
      };
    }

    case "rename_segment": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      const seg = idx >= 0 ? segments[idx] : undefined;
      return {
        title: `Đổi tên phân đoạn #${idx >= 0 ? idx + 1 : action.segmentIndex}`,
        before: seg ? `"${seg.topic}"` : "Phân đoạn đã thay đổi",
        after: `"${action.newTopic}"`,
      };
    }

    case "delete_segment": {
      const idx = segments.findIndex((s) => s.id === action.segmentId);
      const seg = idx >= 0 ? segments[idx] : undefined;
      return {
        title: `Xóa phân đoạn #${idx >= 0 ? idx + 1 : action.segmentIndex}`,
        before: seg
          ? `#${idx + 1}: ${formatTime(seg.start)} – ${formatTime(seg.end)} ("${seg.topic}")`
          : "Phân đoạn đã thay đổi",
        after: "Xóa khỏi timeline (trình phát tự bỏ qua khoảng này)",
      };
    }
  }
}

/**
 * Chọn tối đa `maxSentences` câu transcript liên quan nhất tới câu hỏi/phân đoạn người dùng nhắc tới,
 * thay thế cho việc cắt cứng 15 câu đầu tiên.
 */
export function selectRelevantTranscript(
  sentences: ChatSentenceContext[],
  segments: ChatSegmentContext[],
  query: string,
  activeSegmentId?: string,
  maxSentences = 24
): ChatSentenceContext[] {
  if (!sentences || sentences.length === 0) return [];
  if (sentences.length <= maxSentences) return sentences;

  const picked = new Map<string, ChatSentenceContext>();
  const addSentence = (s: ChatSentenceContext) => {
    if (picked.size < maxSentences && !picked.has(s.id)) {
      picked.set(s.id, s);
    }
  };

  const normalizedQuery = normalizeForSearch(query || "");

  // 1. Ưu tiên câu thoại thuộc các phân đoạn được nhắc số cụ thể (#2, đoạn 2, phân đoạn 2 và 3...)
  const mentionedIndices = new Set<number>();
  const explicitRegex =
    /(?:#|doan|phan\s+doan|segment)\s*(\d+)(?:\s*(?:va|&|-|den|toi)\s*#?(\d+))?/g;
  let match: RegExpExecArray | null = explicitRegex.exec(normalizedQuery);
  while (match !== null) {
    const first = Number(match[1]);
    if (first >= 1 && first <= segments.length) mentionedIndices.add(first - 1);
    if (match[2]) {
      const second = Number(match[2]);
      if (second >= 1 && second <= segments.length) mentionedIndices.add(second - 1);
    }
    match = explicitRegex.exec(normalizedQuery);
  }

  // Nếu nhắc "đoạn này / hiện tại" và có activeSegmentId -> bổ sung đoạn đang chọn
  if (
    activeSegmentId &&
    /(doan nay|hien tai|o day|phan nay)/.test(normalizedQuery)
  ) {
    const activeIdx = segments.findIndex((s) => s.id === activeSegmentId);
    if (activeIdx >= 0) mentionedIndices.add(activeIdx);
  }

  if (mentionedIndices.size > 0) {
    for (const segIdx of Array.from(mentionedIndices)) {
      const seg = segments[segIdx];
      for (const sent of sentences) {
        if (sent.end > seg.start && sent.start < seg.end) {
          addSentence(sent);
        }
      }
    }
  }

  // 2. Lọc theo từ khóa không dấu trong nội dung câu thoại
  const keywords = normalizedQuery
    .replace(/[^a-z0-9\s]/g, " ")
    .split(/\s+/)
    .filter((token) => token.length >= 2 && !/^\d+$/.test(token) && !VIETNAMESE_STOPWORDS.has(token));

  if (keywords.length > 0 && picked.size < maxSentences) {
    const scored = sentences
      .map((sent) => {
        const normText = normalizeForSearch(sent.text);
        let score = 0;
        for (const kw of keywords) {
          if (normText.includes(kw)) score += 1;
        }
        return { sent, score };
      })
      .filter((item) => item.score > 0)
      .sort((a, b) => b.score - a.score || a.sent.start - b.sent.start);

    for (const item of scored) {
      addSentence(item.sent);
      if (picked.size >= maxSentences) break;
    }
  }

  // 3. Nếu vẫn còn chỗ trống (vd: câu hỏi tóm tắt toàn video), lấy mẫu rải đều toàn thời lượng
  if (picked.size < maxSentences) {
    const remaining = maxSentences - picked.size;
    const step = sentences.length / remaining;
    for (let i = 0; i < remaining; i++) {
      const idx = Math.min(sentences.length - 1, Math.floor(i * step));
      addSentence(sentences[idx]);
    }
  }

  return Array.from(picked.values()).sort((a, b) => a.start - b.start);
}

/**
 * Xây dựng System Prompt cho Chatbot AutoCut với nguyên tắc Đề xuất hướng giải quyết → Xác nhận → Thực thi.
 */
export function buildChatSystemPrompt(
  videoContext: ChatVideoContext | undefined,
  latestUserQuery: string
): string {
  let systemPrompt = `Bạn là Trợ lý AI AutoCut - trợ lý biên tập video, bóc băng giọng nói và quản lý timeline chuyên nghiệp.
Nhiệm vụ của bạn:
1. Giải đáp thắc mắc về nội dung video, tóm tắt chính xác theo phân đoạn và bóc băng transcript.
2. Hỗ trợ người dùng chỉnh sửa phân đoạn trực tiếp trên timeline (gộp đoạn liền kề, dời mốc bắt đầu/kết thúc, tách đoạn, đổi tên, xóa đoạn, hoặc nhảy tới mốc thời gian).
3. Luôn trả lời bằng tiếng Việt thân thiện, rõ ràng, gãy gọn, tập trung vào video đang chỉnh sửa.

[QUY TẮC BẮT BUỘC TRƯỚC KHI THAO TÁC TIMELINE]:
- KHÔNG BAO GIỜ khẳng định "đã thực hiện xong" khi mới đề xuất. Hệ thống chỉ áp dụng thay đổi sau khi người dùng xác nhận.
- Trước mọi thao tác sửa timeline, luôn trình bày ngắn gọn theo 3 ý:
  1. Hướng giải quyết đề xuất (làm gì và vì sao; nếu yêu cầu mơ hồ như "lùi 1 giây cho phân đoạn 1" trong khi đoạn #1 đang bắt đầu ở 00:00 thì giải thích rõ và đề xuất phương án hợp lý như lùi mốc kết thúc).
  2. Thay đổi dự kiến (Trước → Sau: số thứ tự đoạn, mốc thời gian mm:ss, tiêu đề).
  3. Câu hỏi xác nhận rõ ràng (ví dụ: "Bạn xác nhận để mình áp dụng thay đổi này lên timeline chứ?").
- Nếu người dùng muốn thao tác timeline hợp lệ, gắn ĐÚNG 1 block JSON ở cuối câu trả lời theo định dạng:
\`\`\`autocut-actions
[ ... ]
\`\`\`
Các loại action hỗ trợ (dùng chỉ số 1-based theo danh sách phân đoạn #1..#N):
- Gộp phân đoạn liền kề: {"type":"merge_segments","fromIndex":2,"toIndex":3,"newTopic":"Tên mới ngắn gọn"}
- Dời mốc start/end: {"type":"adjust_boundary","segmentIndex":1,"edge":"end","deltaSeconds":-1,"syncNeighbor":true} (hoặc dùng "newTime":29.0)
- Tách phân đoạn: {"type":"split_segment","segmentIndex":2,"splitTime":50.0,"firstTopic":"Tên phần 1","secondTopic":"Tên phần 2"}
- Đổi tên phân đoạn: {"type":"rename_segment","segmentIndex":1,"newTopic":"Tên mới"}
- Xóa phân đoạn: {"type":"delete_segment","segmentIndex":4}
- Gợi ý nghe thử mốc thời gian (không sửa timeline): {"type":"seek","time":70.0,"label":"Điểm nối #2 & #3"}
- Nếu chỉ trả lời hỏi đáp/tóm tắt thông thường hoặc yêu cầu không khả thi (vd: gộp 2 đoạn không liền kề), KHÔNG xuất block autocut-actions mà giải thích rõ lý do và gợi ý hướng xử lý thay thế.`;

  if (!videoContext) {
    return systemPrompt;
  }

  const segments = videoContext.segments || [];
  const totalDuration = resolveEffectiveDuration(segments, videoContext.totalDuration);

  systemPrompt += `\n\n[DỮ LIỆU VIDEO HIỆN TẠI]:
- Tên video: ${videoContext.videoTitle || "Chưa đặt tên"}
- Bài học: ${videoContext.lesson || "Mặc định"}
- Tổng thời lượng: ${totalDuration > 0 ? `${totalDuration.toFixed(1)}s (${formatTime(totalDuration)})` : "Chưa xác định"}`;

  if (typeof videoContext.currentTime === "number" && Number.isFinite(videoContext.currentTime)) {
    systemPrompt += `\n- Playhead hiện tại: ${videoContext.currentTime.toFixed(1)}s (${formatTime(videoContext.currentTime)})`;
  }

  if (segments.length > 0) {
    const activeIdx = videoContext.activeSegmentId
      ? segments.findIndex((s) => s.id === videoContext.activeSegmentId)
      : -1;
    if (activeIdx >= 0) {
      systemPrompt += `\n- Phân đoạn đang chọn: #${activeIdx + 1} ("${segments[activeIdx].topic}")`;
    }

    systemPrompt += `\n- Danh sách ${segments.length} phân đoạn hiện tại trên Timeline:`;
    segments.forEach((seg, idx) => {
      const videoTag = typeof seg.videoIndex === "number" ? ` [Video ${seg.videoIndex}]` : "";
      systemPrompt += `\n  #${idx + 1} [${seg.start.toFixed(1)}s -> ${seg.end.toFixed(1)}s] (${formatTime(seg.start)}-${formatTime(seg.end)})${videoTag}: "${seg.topic}"`;
    });
  }

  const transcript = videoContext.transcript || [];
  if (transcript.length > 0) {
    const selected = selectRelevantTranscript(
      transcript,
      segments,
      latestUserQuery,
      videoContext.activeSegmentId,
      24
    );
    systemPrompt += `\n- Bóc băng transcript liên quan (${selected.length}/${transcript.length} câu thoại):`;
    selected.forEach((sent) => {
      systemPrompt += `\n  [${sent.start.toFixed(1)}s - ${sent.end.toFixed(1)}s] ${sent.text}`;
    });
  }

  return systemPrompt;
}
