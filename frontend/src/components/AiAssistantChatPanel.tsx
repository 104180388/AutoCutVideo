"use client";

import React, { useState, useRef, useEffect } from "react";
import type { JoinedVideoClip, Segment, Sentence } from "@/types";
import { fetchAvailableAiProviders, sendAiChatBackend } from "@/lib/admin";
import {
  Send,
  Sparkles,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  Loader2,
  Bot,
  RefreshCw,
  Timer as TimerIcon,
  Check,
  X,
  RotateCcw,
  Clock,
  AlertTriangle,
} from "lucide-react";
import { describeRetryAfter, readRateLimitError } from "@/lib/rateLimitFeedback";
import {
  applyChatActions,
  buildSegmentsFingerprint,
  canUndoAppliedProposal,
  classifyConfirmationIntent,
  describeChatAction,
  resolveProposalPreviews,
  type ChatActionPreview,
  type ChatTimelineAction,
  type SeekAction,
} from "@/lib/chatActions";
import { apiFetch } from "@/lib/http";
import { formatTime } from "@/lib/utils";

export type ProposalStatus = "pending" | "applied" | "cancelled" | "superseded" | "failed";

/**
 * Lỗi riêng cho trường hợp bị giới hạn tần suất, để phần hiển thị phân biệt được
 * với lỗi mạng — hai thứ cần câu thông báo khác nhau.
 */
class RateLimitedInChat extends Error {
  constructor(message: string) {
    super(message);
    this.name = "RateLimitedInChat";
  }
}

export interface ChatMessage {
  id: string;
  sender: "bot" | "user";
  text: string;
  timestamp?: string;
  provider?: string;
  isWelcome?: boolean;
  proposedActions?: ChatTimelineAction[];
  actionPreviews?: ChatActionPreview[];
  proposalStatus?: ProposalStatus;
  proposalNote?: string;
  appliedSegmentsFingerprint?: string;
  seekActions?: SeekAction[];
  rejectedReasons?: string[];
}

export type AiProvider = "groq" | "gemini" | "chatgpt" | "claude";

const AI_MODELS: { id: AiProvider; name: string; badge: string; iconBg: string }[] = [
  { id: "groq", name: "Groq Llama", badge: "Siêu tốc", iconBg: "bg-orange-500" },
  { id: "gemini", name: "Gemini", badge: "Google", iconBg: "bg-blue-500" },
  { id: "chatgpt", name: "ChatGPT", badge: "OpenAI", iconBg: "bg-emerald-600" },
  { id: "claude", name: "Claude AI", badge: "Anthropic", iconBg: "bg-purple-600" },
];

interface AiAssistantChatPanelProps {
  segments: Segment[];
  videoTitle: string;
  lesson?: string;
  activeSegmentId?: string;
  currentTime?: number;
  totalDuration?: number;
  joinedVideos?: JoinedVideoClip[];
  sentences?: Sentence[];
  isAnalyzing?: boolean;
  /** F06 — số giây còn phải chờ sau khi bị 429; nút Phân tích AI bị khoá tới khi hết. */
  rateLimitWaitSeconds?: number;
  canUndo?: boolean;
  onAnalyzeAI?: () => void;
  onReAnalyzeAI?: () => void;
  onApplySegments?: (
    newSegments: Segment[],
    options?: {
      action?: "delete" | "merge" | "update";
      focusSegmentId?: string;
      summary?: string;
    }
  ) => void;
  onUndo?: () => void;
  onSeek?: (time: number) => void;
  onOpenSegmentDetail?: (segment: Segment, index: number) => void;
}

const ASSISTANT_LABEL = "Trợ lý AI";

function buildWelcomeMessageText(videoTitle: string, segmentCount: number): string {
  return `Xin chào! Mình là Trợ lý AI AutoCut. Đã nạp video "${videoTitle || "hiện tại"}" (${segmentCount} phân đoạn). Bạn muốn chỉnh sửa, tóm tắt hay gộp phân đoạn nào?`;
}

export const AiAssistantChatPanel: React.FC<AiAssistantChatPanelProps> = ({
  segments,
  videoTitle,
  lesson,
  activeSegmentId,
  currentTime,
  totalDuration,
  joinedVideos = [],
  sentences = [],
  isAnalyzing = false,
  rateLimitWaitSeconds = 0,
  canUndo = false,
  onAnalyzeAI,
  onReAnalyzeAI,
  onApplySegments,
  onUndo,
  onSeek,
}) => {
  const [selectedModel, setSelectedModel] = useState<AiProvider>("groq");
  const [isModelDropdownOpen, setIsModelDropdownOpen] = useState(false);
  const [providerAvailability, setProviderAvailability] = useState<Record<string, boolean>>({});
  const dropdownRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    let active = true;
    fetchAvailableAiProviders().then((items) => {
      if (!active || items.length === 0) return;
      const map: Record<string, boolean> = {};
      for (const item of items) {
        map[item.chatModelId] = Boolean(item.available);
      }
      setProviderAvailability(map);
    });
    return () => {
      active = false;
    };
  }, []);

  const [messages, setMessages] = useState<ChatMessage[]>([
    {
      id: "msg_1",
      sender: "bot",
      isWelcome: true,
      text: buildWelcomeMessageText(videoTitle, segments.length),
      provider: ASSISTANT_LABEL,
    },
  ]);

  const [inputText, setInputText] = useState("");
  const [isLoading, setIsLoading] = useState(false);
  const messagesEndRef = useRef<HTMLDivElement>(null);
  const abortControllerRef = useRef<AbortController | null>(null);
  const sessionEpochRef = useRef(0);
  const segmentsRef = useRef(segments);
  segmentsRef.current = segments;

  const prevVideoTitleRef = useRef(videoTitle);
  useEffect(() => {
    if (videoTitle && videoTitle !== prevVideoTitleRef.current) {
      prevVideoTitleRef.current = videoTitle;
      sessionEpochRef.current += 1;
      abortControllerRef.current?.abort();
      abortControllerRef.current = null;
      setIsLoading(false);
      setMessages([
        {
          id: `msg_${Date.now()}`,
          sender: "bot",
          isWelcome: true,
          text: buildWelcomeMessageText(videoTitle, segmentsRef.current.length),
          provider: ASSISTANT_LABEL,
        },
      ]);
    }
  }, [videoTitle]);

  useEffect(() => {
    const nextText = buildWelcomeMessageText(videoTitle, segments.length);
    setMessages((prev) => {
      if (prev.length !== 1 || !prev[0].isWelcome || prev[0].text === nextText) {
        return prev;
      }
      return [{ ...prev[0], text: nextText }];
    });
  }, [videoTitle, segments.length]);

  useEffect(() => {
    return () => {
      sessionEpochRef.current += 1;
      abortControllerRef.current?.abort();
      abortControllerRef.current = null;
    };
  }, []);

  // Resizable Chat Panel width (kéo sang trái / sang phải tương tự như thanh Timeline)
  const DEFAULT_WIDTH = 520;
  const MIN_WIDTH = 320;
  const MAX_WIDTH = 950;

  const [panelWidth, setPanelWidth] = useState<number>(() => {
    if (typeof window !== "undefined") {
      const saved = localStorage.getItem("autocut_ai_panel_width");
      if (saved) {
        const parsed = parseInt(saved, 10);
        if (!isNaN(parsed) && parsed >= MIN_WIDTH && parsed <= MAX_WIDTH) {
          return parsed;
        }
      }
    }
    return DEFAULT_WIDTH;
  });

  const [isCollapsed, setIsCollapsed] = useState<boolean>(() => {
    if (typeof window !== "undefined") {
      return localStorage.getItem("autocut_ai_panel_collapsed") === "true";
    }
    return false;
  });

  const isResizingRef = useRef(false);

  const handleStartResize = (e: React.MouseEvent) => {
    e.preventDefault();
    isResizingRef.current = true;
    const startX = e.clientX;
    const startW = panelWidth;
    document.body.style.cursor = "col-resize";
    document.body.style.userSelect = "none";

    let currentW = startW;

    const handleMouseMove = (ev: MouseEvent) => {
      if (!isResizingRef.current) return;
      // Kéo sang trái (ev.clientX < startX) -> khung AI to ra
      // Kéo sang phải (ev.clientX > startX) -> khung AI nhỏ lại, video to ra
      const delta = startX - ev.clientX;
      const maxAllowed = typeof window !== "undefined"
        ? Math.min(MAX_WIDTH, window.innerWidth - 420)
        : MAX_WIDTH;
      const nextW = Math.max(MIN_WIDTH, Math.min(maxAllowed, startW + delta));
      currentW = nextW;
      setPanelWidth(nextW);
      if (isCollapsed) setIsCollapsed(false);
    };

    const handleMouseUp = () => {
      isResizingRef.current = false;
      document.body.style.cursor = "";
      document.body.style.userSelect = "";
      window.removeEventListener("mousemove", handleMouseMove);
      window.removeEventListener("mouseup", handleMouseUp);
      try {
        localStorage.setItem("autocut_ai_panel_width", currentW.toString());
      } catch {}
    };

    window.addEventListener("mousemove", handleMouseMove);
    window.addEventListener("mouseup", handleMouseUp);
  };

  const handleResetWidth = () => {
    setPanelWidth(DEFAULT_WIDTH);
    setIsCollapsed(false);
    try {
      localStorage.setItem("autocut_ai_panel_width", DEFAULT_WIDTH.toString());
      localStorage.setItem("autocut_ai_panel_collapsed", "false");
    } catch {}
  };

  const handleToggleCollapse = () => {
    setIsCollapsed((prev) => {
      const next = !prev;
      try {
        localStorage.setItem("autocut_ai_panel_collapsed", next ? "true" : "false");
      } catch {}
      return next;
    });
  };

  const scrollToBottom = () => {
    messagesEndRef.current?.scrollIntoView({ behavior: "smooth" });
  };

  useEffect(() => {
    scrollToBottom();
  }, [messages, isLoading]);

  useEffect(() => {
    const handleClickOutside = (e: MouseEvent) => {
      if (dropdownRef.current && !dropdownRef.current.contains(e.target as Node)) {
        setIsModelDropdownOpen(false);
      }
    };
    document.addEventListener("mousedown", handleClickOutside);
    return () => document.removeEventListener("mousedown", handleClickOutside);
  }, []);

  const currentModelObj = AI_MODELS.find((m) => m.id === selectedModel) || AI_MODELS[0];

  const lastAppliedMsgId = [...messages]
    .reverse()
    .find((m) => m.proposalStatus === "applied")?.id;
  const currentSegmentsFingerprint = buildSegmentsFingerprint(segments);

  const handleConfirmProposal = (msgId: string) => {
    if (isLoading) return;
    const target = messages.find((m) => m.id === msgId);
    if (!target || target.proposalStatus !== "pending" || !target.proposedActions?.length) {
      return;
    }

    const frozenPreviews = target.proposedActions.map((act) => describeChatAction(act, segments));
    const result = applyChatActions(segments, target.proposedActions, {
      totalDuration,
      joinedVideos,
      sentences,
    });

    if (!result.ok) {
      setMessages((prev) =>
        prev.map((m) =>
          m.id === msgId
            ? {
                ...m,
                actionPreviews: frozenPreviews,
                proposalStatus: "failed",
                proposalNote: result.reason,
              }
            : m
        )
      );
      return;
    }

    const appliedFingerprint = buildSegmentsFingerprint(result.segments);
    onApplySegments?.(result.segments, {
      action: result.primaryActionType,
      focusSegmentId: result.focusSegmentId,
      summary: result.summary,
    });

    setMessages((prev) =>
      prev.map((m) =>
        m.id === msgId
          ? {
              ...m,
              actionPreviews: frozenPreviews,
              proposalStatus: "applied",
              proposalNote: result.summary,
              appliedSegmentsFingerprint: appliedFingerprint,
            }
          : m
      )
    );
  };

  const handleCancelProposal = (msgId: string) => {
    if (isLoading) return;
    setMessages((prev) =>
      prev.map((m) =>
        m.id === msgId && m.proposalStatus === "pending"
          ? {
              ...m,
              actionPreviews: m.proposedActions
                ? m.proposedActions.map((act) => describeChatAction(act, segments))
                : m.actionPreviews,
              proposalStatus: "cancelled",
              proposalNote: "Đã hủy đề xuất. Timeline giữ nguyên.",
            }
          : m
      )
    );
  };

  const handleUndoProposal = (msgId: string) => {
    const target = messages.find((m) => m.id === msgId);
    if (
      !onUndo ||
      !target ||
      !canUndoAppliedProposal({
        msgId: target.id,
        proposalStatus: target.proposalStatus,
        appliedSegmentsFingerprint: target.appliedSegmentsFingerprint,
        lastAppliedMsgId,
        currentSegmentsFingerprint,
        canUndo,
      })
    ) {
      return;
    }
    onUndo();
    setMessages((prev) =>
      prev.map((m) =>
        m.id === msgId
          ? {
              ...m,
              proposalStatus: "cancelled",
              proposalNote: "Đã hoàn tác thay đổi này.",
              appliedSegmentsFingerprint: undefined,
            }
          : m
      )
    );
  };

  // Gợi ý nhanh đi qua quy trình AI Đề xuất -> Xác nhận
  const handleSuggestMerge = () => {
    sendPromptToAi(
      "Kiểm tra danh sách phân đoạn hiện tại và đề xuất xem có cặp phân đoạn liền kề nào nên gộp thành 1 không."
    );
  };

  const handleSuggestSplit = () => {
    sendPromptToAi(
      "Đề xuất vị trí tách hợp lý cho phân đoạn đang chọn (hoặc phân đoạn dài nhất) giúp tôi."
    );
  };

  const handleSummarizeVideo = () => {
    sendPromptToAi("Tóm tắt các phân đoạn chính và nội dung quan trọng của video này giúp tôi.");
  };

  // Gửi tin nhắn thực tế qua API /api/chat (hoặc xử lý xác nhận tự nhiên cho đề xuất đang chờ)
  const sendPromptToAi = async (promptText: string) => {
    const trimmed = promptText.trim();
    if (!trimmed || isLoading) return;

    const now = Date.now();
    const userMsg: ChatMessage = {
      id: `user_${now}`,
      sender: "user",
      text: trimmed,
    };

    const pendingMsg = [...messages]
      .reverse()
      .find((m) => m.proposalStatus === "pending" && m.proposedActions && m.proposedActions.length > 0);

    if (pendingMsg?.proposedActions) {
      const intent = classifyConfirmationIntent(trimmed);
      if (intent === "confirm") {
        const frozenPreviews = pendingMsg.proposedActions.map((act) =>
          describeChatAction(act, segments)
        );
        const result = applyChatActions(segments, pendingMsg.proposedActions, {
          totalDuration,
          joinedVideos,
          sentences,
        });
        const appliedFingerprint = result.ok
          ? buildSegmentsFingerprint(result.segments)
          : undefined;
        if (result.ok) {
          onApplySegments?.(result.segments, {
            action: result.primaryActionType,
            focusSegmentId: result.focusSegmentId,
            summary: result.summary,
          });
        }
        setInputText("");
        setMessages((prev) => [
          ...prev.map((m) =>
            m.id === pendingMsg.id
              ? {
                  ...m,
                  actionPreviews: frozenPreviews,
                  proposalStatus: (result.ok ? "applied" : "failed") as ProposalStatus,
                  proposalNote: result.ok ? result.summary : result.reason,
                  appliedSegmentsFingerprint: appliedFingerprint,
                }
              : m
          ),
          userMsg,
          {
            id: `bot_${now + 1}`,
            sender: "bot",
            text: result.ok
              ? `✓ Đã áp dụng lên timeline: ${result.summary}. Bạn có thể bấm Hoàn tác hoặc Ctrl+Z nếu muốn quay lại.`
              : `⚠️ Không thể áp dụng đề xuất vừa rồi: ${result.reason}`,
            provider: ASSISTANT_LABEL,
          },
        ]);
        return;
      }

      if (intent === "cancel") {
        const frozenPreviews = pendingMsg.proposedActions.map((act) =>
          describeChatAction(act, segments)
        );
        setInputText("");
        setMessages((prev) => [
          ...prev.map((m) =>
            m.id === pendingMsg.id
              ? {
                  ...m,
                  actionPreviews: frozenPreviews,
                  proposalStatus: "cancelled" as ProposalStatus,
                  proposalNote: "Đã hủy đề xuất. Timeline giữ nguyên.",
                }
              : m
          ),
          userMsg,
          {
            id: `bot_${now + 1}`,
            sender: "bot",
            text: "Đã hủy đề xuất vừa rồi. Timeline vẫn giữ nguyên — bạn muốn mình chỉnh theo phương án nào khác không?",
            provider: ASSISTANT_LABEL,
          },
        ]);
        return;
      }
    }

    const requestEpoch = sessionEpochRef.current;
    const controller = new AbortController();
    abortControllerRef.current?.abort();
    abortControllerRef.current = controller;

    const currentHistory = [...messages, userMsg];
    setMessages(currentHistory);
    setInputText("");
    setIsLoading(true);

    try {
      let data: {
        reply?: string;
        provider?: string;
        actions?: ChatTimelineAction[];
        seekActions?: SeekAction[];
        rejectedReasons?: string[];
        requiresConfirmation?: boolean;
      };

      const callBackendFallback = async () =>
        sendAiChatBackend({
          messages: currentHistory.map((m) => ({
            role: (m.sender === "user" ? "user" : "assistant") as "user" | "assistant",
            content: m.text,
          })),
          model: selectedModel,
          videoContext: {
            videoTitle,
            segments: segments.map((s) => ({
              id: s.id,
              topic: s.topic,
              start: s.start,
              end: s.end,
            })),
            transcript: sentences.map((s) => ({
              id: s.id,
              text: s.text,
              start: s.start,
              end: s.end,
            })),
          },
        });

      if (selectedModel !== "groq") {
        const res = await callBackendFallback();
        if (requestEpoch !== sessionEpochRef.current || controller.signal.aborted) {
          return;
        }
        if (!res.ok || res.missingKey || !res.reply) {
          throw new Error(res.error || "Không thể kết nối máy chủ AI");
        }
        data = {
          reply: res.reply,
          provider: res.provider || currentModelObj.name,
          actions: [],
          seekActions: [],
          rejectedReasons: [],
        };
      } else {
        const resp = await apiFetch("/api/chat", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          signal: controller.signal,
          body: JSON.stringify({
            messages: currentHistory.map((m) => {
              let content = m.text;
              if (m.sender === "bot" && m.proposalStatus === "applied" && m.proposalNote) {
                content += `\n[Trạng thái hệ thống: Đã áp dụng lên timeline — ${m.proposalNote}]`;
              } else if (m.sender === "bot" && m.proposalStatus === "cancelled") {
                content += "\n[Trạng thái hệ thống: Người dùng đã hủy đề xuất này]";
              }
              return {
                role: m.sender === "user" ? "user" : "assistant",
                content,
              };
            }),
            videoContext: {
              videoTitle,
              lesson,
              totalDuration,
              currentTime,
              activeSegmentId,
              segments: segments.map((s) => ({
                id: s.id,
                topic: s.topic,
                start: s.start,
                end: s.end,
                videoIndex: s.videoIndex,
              })),
              transcript: sentences.map((s) => ({
                id: s.id,
                text: s.text,
                start: s.start,
                end: s.end,
              })),
              joinedVideos:
                joinedVideos.length > 1
                  ? joinedVideos.map((v) => ({
                      startOffset: v.startOffset,
                      endOffset: v.endOffset,
                    }))
                  : undefined,
            },
          }),
        });

        if (requestEpoch !== sessionEpochRef.current || controller.signal.aborted) {
          return;
        }

        if (resp.status === 401) {
          setMessages((prev) => [
            ...prev,
            {
              id: `bot_${Date.now()}`,
              sender: "bot",
              text: "⚠️ Phiên đăng nhập đã hết hạn. Bạn vui lòng đăng nhập lại để tiếp tục dùng Trợ lý AI nhé!",
              provider: "Hệ thống",
            },
          ]);
          return;
        }

        if (!resp.ok) {
          // F06 — 429 phải nói rõ là bị giới hạn và còn bao lâu, không phải "mất mạng".
          const limited = await readRateLimitError(resp);
          if (requestEpoch !== sessionEpochRef.current || controller.signal.aborted) {
            return;
          }
          if (limited) {
            throw new RateLimitedInChat(limited.message);
          }
          const fallbackRes = await callBackendFallback();
          if (requestEpoch !== sessionEpochRef.current || controller.signal.aborted) {
            return;
          }
          if (fallbackRes.ok && !fallbackRes.missingKey && fallbackRes.reply) {
            data = {
              reply: fallbackRes.reply,
              provider: fallbackRes.provider || currentModelObj.name,
              actions: [],
              seekActions: [],
              rejectedReasons: [],
            };
          } else {
            throw new Error(`Mã lỗi HTTP: ${resp.status}`);
          }
        } else {
          data = await resp.json();
          if (requestEpoch !== sessionEpochRef.current || controller.signal.aborted) {
            return;
          }
        }
      }

      const botReply = data.reply || "Xin lỗi, hiện tại mình chưa nhận được phản hồi từ mô hình AI.";
      const proposedActions: ChatTimelineAction[] = Array.isArray(data.actions) ? data.actions : [];
      const seekActions: SeekAction[] = Array.isArray(data.seekActions) ? data.seekActions : [];
      const rejectedReasons: string[] = Array.isArray(data.rejectedReasons) ? data.rejectedReasons : [];

      // Mọi yêu cầu chỉnh sửa phân đoạn luôn dừng ở trạng thái chờ xác nhận trước khi thực sự thay đổi timeline
      const nextStatus: ProposalStatus | undefined =
        proposedActions.length > 0 ? "pending" : undefined;

      setMessages((prev) => {
        const latestSegments = segmentsRef.current;
        const updatedPrev =
          proposedActions.length > 0
            ? prev.map((m) =>
                m.proposalStatus === "pending"
                  ? {
                      ...m,
                      actionPreviews: m.proposedActions
                        ? m.proposedActions.map((act) => describeChatAction(act, latestSegments))
                        : m.actionPreviews,
                      proposalStatus: "superseded" as ProposalStatus,
                      proposalNote: "Đã được thay thế bởi thao tác mới bên dưới.",
                    }
                  : m
              )
            : prev;

        return [
          ...updatedPrev,
          {
            id: `bot_${Date.now()}`,
            sender: "bot",
            text: botReply,
            provider: data.provider || ASSISTANT_LABEL,
            proposedActions: proposedActions.length > 0 ? proposedActions : undefined,
            proposalStatus: nextStatus,
            seekActions: seekActions.length > 0 ? seekActions : undefined,
            rejectedReasons: rejectedReasons.length > 0 ? rejectedReasons : undefined,
          },
        ];
      });
    } catch (err) {
      if (requestEpoch !== sessionEpochRef.current || controller.signal.aborted) {
        return;
      }
      // F06 — bị giới hạn thì hiện tin nhắn riêng, tách khỏi nhánh "mất kết nối"
      // để người dùng không đi kiểm tra mạng vô ích.
      const rateLimited = err instanceof RateLimitedInChat;
      setMessages((prev) => [
        ...prev,
        {
          id: `bot_${Date.now()}`,
          sender: "bot",
          text: rateLimited
            ? `⏳ Bạn đã gửi quá nhiều tin nhắn, vui lòng chờ rồi thử lại. (${
                (err as Error).message
              })`
            : "⚠️ Không thể kết nối tới Trợ lý AI. Bạn vui lòng kiểm tra lại kết nối mạng, API key trong mục Quản trị hoặc thử lại sau nhé!",
          provider: "Hệ thống",
        },
      ]);
    } finally {
      if (abortControllerRef.current === controller) {
        abortControllerRef.current = null;
      }
      if (requestEpoch === sessionEpochRef.current) {
        setIsLoading(false);
      }
    }
  };

  const handleSendMessage = (e?: React.FormEvent) => {
    if (e) e.preventDefault();
    sendPromptToAi(inputText);
  };

  if (isCollapsed) {
    return (
      <aside className="w-14 bg-white/70 dark:bg-black/50 backdrop-blur-md border-l border-slate-200/80 dark:border-white/10 flex flex-col items-center py-3 shrink-0 select-none z-10 text-slate-800 dark:text-slate-100 shadow-[-1px_0_3px_rgba(0,0,0,0.02)] transition-all duration-200 relative">
        <button
          onClick={handleToggleCollapse}
          className="w-10 h-10 rounded-xl bg-indigo-600 hover:bg-indigo-700 text-white flex items-center justify-center shadow-md transition hover:scale-105 active:scale-95 cursor-pointer mb-3"
          title="Mở rộng Trợ lý AI (Kéo ra)"
        >
          <Bot className="w-5 h-5" />
        </button>
        <button
          onClick={handleToggleCollapse}
          className="text-slate-500 hover:text-indigo-600 dark:text-slate-400 dark:hover:text-indigo-400 p-1.5 rounded-lg transition hover:bg-white/50 dark:hover:bg-white/10 mb-2 cursor-pointer"
          title="Mở rộng khung chat"
        >
          <ChevronLeft className="w-5 h-5" />
        </button>
        <div className="flex-1 flex items-center justify-center">
          <span className="[writing-mode:vertical-lr] rotate-180 text-xs font-bold uppercase tracking-widest text-slate-400 dark:text-slate-500">
            Trợ lý AI
          </span>
        </div>
      </aside>
    );
  }

  return (
    <aside
      style={{ width: `${panelWidth}px` }}
      className="relative bg-white/70 dark:bg-black/50 backdrop-blur-md border-l border-slate-200/80 dark:border-white/10 flex flex-col shrink-0 select-none z-10 text-slate-800 dark:text-slate-100 shadow-[-1px_0_3px_rgba(0,0,0,0.02)] transition-colors duration-200"
    >
      {/* Thanh kéo điều chỉnh độ rộng ngăn cách giữa Video và Chatbox AI (kéo sang trái/phải tương tự Timeline) */}
      <div
        onMouseDown={handleStartResize}
        onDoubleClick={handleResetWidth}
        className="w-4 -left-2 absolute top-0 bottom-0 z-40 cursor-col-resize group flex items-center justify-center hover:bg-indigo-500/15 active:bg-indigo-600/30 transition select-none"
        title="Kéo sang trái / phải để mở rộng hoặc thu nhỏ Chatbox AI & Video (Nhấp đúp để về mặc định 520px)"
      >
        <div className="w-1.5 h-16 rounded-full bg-slate-300 dark:bg-white/20 group-hover:bg-indigo-600 group-hover:h-24 group-active:bg-indigo-600 transition-all shadow-xs flex flex-col items-center justify-center gap-1.5">
          <div className="w-0.5 h-0.5 rounded-full bg-white opacity-80" />
          <div className="w-0.5 h-0.5 rounded-full bg-white opacity-80" />
          <div className="w-0.5 h-0.5 rounded-full bg-white opacity-80" />
        </div>
      </div>

      {/* Header: Trợ lý AI */}
      <div className="h-12 border-b border-slate-200/80 dark:border-white/10 px-4 flex items-center justify-between bg-white/60 dark:bg-black/40 backdrop-blur-sm shrink-0">
        <div className="flex items-center gap-2">
          <div className="w-7 h-7 rounded-xl bg-indigo-600 text-white flex items-center justify-center shadow-xs">
            <Bot className="w-4 h-4" />
          </div>
          <span className="font-bold text-base sm:text-lg text-slate-900 dark:text-white tracking-tight">
            Trợ lý AI
          </span>
          <span className="text-[10px] font-mono text-slate-400 dark:text-slate-500 hidden sm:inline px-1.5 py-0.5 bg-slate-100 dark:bg-white/5 rounded-md">
            {panelWidth}px
          </span>
        </div>

        <div className="flex items-center gap-2">
          {/* Góc trên: Model Selector Dropdown cho người dùng chọn AI */}
          <div className="relative" ref={dropdownRef}>
            <button
              onClick={() => setIsModelDropdownOpen(!isModelDropdownOpen)}
              className="flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 border border-slate-200/80 dark:border-white/10 text-xs sm:text-sm font-bold text-slate-800 dark:text-slate-100 transition cursor-pointer shadow-2xs"
              title="Chọn mô hình AI (ChatGPT, Gemini, Claude, Groq)"
            >
              <span className={`w-2.5 h-2.5 rounded-full ${currentModelObj.iconBg}`} />
              <span className="text-xs sm:text-sm font-bold text-slate-800 dark:text-slate-100">{currentModelObj.name}</span>
              <ChevronDown className="w-3.5 h-3.5 text-slate-400 ml-0.5" />
            </button>

            {isModelDropdownOpen && (
              <div className="absolute right-0 mt-1.5 w-56 bg-white dark:bg-slate-900 border border-slate-200 dark:border-white/10 rounded-2xl shadow-xl p-1.5 z-50 animate-in fade-in zoom-in-95 duration-100 text-slate-800 dark:text-slate-100">
                <div className="px-2.5 py-1 text-[11px] font-bold text-slate-400 uppercase tracking-wider">
                  Chọn mô hình AI
                </div>
                {AI_MODELS.map((item) => {
                  const unavailable = providerAvailability[item.id] === false;
                  return (
                    <button
                      key={item.id}
                      onClick={() => {
                        setSelectedModel(item.id);
                        setIsModelDropdownOpen(false);
                      }}
                      className={`w-full flex items-center justify-between px-3 py-2.5 rounded-xl text-xs sm:text-sm font-medium transition cursor-pointer ${
                        selectedModel === item.id
                          ? "bg-indigo-50 dark:bg-indigo-950/60 text-indigo-700 dark:text-indigo-300 font-bold"
                          : "text-slate-700 dark:text-slate-200 hover:bg-slate-50 dark:hover:bg-white/10 hover:text-slate-900 dark:hover:text-white"
                      } ${unavailable ? "opacity-65" : ""}`}
                    >
                      <div className="flex items-center gap-2.5">
                        <span className={`w-2.5 h-2.5 rounded-full ${item.iconBg}`} />
                        <span className="text-xs sm:text-sm">{item.name}</span>
                      </div>
                      <span
                        className={`text-[10px] px-2 py-0.5 rounded-md font-semibold ${
                          unavailable
                            ? "bg-amber-50 dark:bg-amber-950/50 text-amber-700 dark:text-amber-300"
                            : "bg-slate-100 dark:bg-white/10 text-slate-500 dark:text-slate-300"
                        }`}
                      >
                        {unavailable ? "Chưa có key" : item.badge}
                      </span>
                    </button>
                  );
                })}
              </div>
            )}
          </div>

          {/* Nút thu nhỏ / đóng tạm thời để video mở rộng tối đa */}
          <button
            onClick={handleToggleCollapse}
            className="p-1.5 rounded-xl hover:bg-slate-100 dark:hover:bg-white/10 text-slate-400 hover:text-slate-700 dark:hover:text-slate-200 transition cursor-pointer"
            title="Thu nhỏ Trợ lý AI để mở rộng tối đa khung Video"
          >
            <ChevronRight className="w-4 h-4" />
          </button>
        </div>
      </div>

      {/* Re-analyze banner if video not analyzed or quick trigger */}
      {onAnalyzeAI && (
        <div className="px-4 py-2 bg-gradient-to-r from-indigo-50/70 via-purple-50/60 to-blue-50/70 dark:from-indigo-950/40 dark:via-purple-950/30 dark:to-blue-950/40 border-b border-indigo-100/90 dark:border-white/10 flex items-center justify-between shrink-0">
          <div className="flex items-center gap-2 text-xs sm:text-sm font-bold text-indigo-950 dark:text-indigo-200">
            <Sparkles className="w-4 h-4 text-indigo-600 dark:text-indigo-400" />
            <span>Phân tích giọng nói & bóc băng AI</span>
          </div>
          <div className="flex items-center gap-1.5">
            {onReAnalyzeAI && (
              <button
                onClick={onReAnalyzeAI}
                disabled={isAnalyzing}
                className="text-xs font-bold px-2.5 py-1.5 rounded-xl bg-indigo-50 hover:bg-indigo-100 text-indigo-700 border border-indigo-200 shadow-2xs transition flex items-center gap-1.5 disabled:opacity-50 cursor-pointer"
                title="Bắt buộc chạy lại AI từ đầu (bỏ qua cache)"
              >
                <RefreshCw className="w-3.5 h-3.5 text-indigo-600" />
                <span>Chạy lại AI</span>
              </button>
            )}
            {onAnalyzeAI && (
              <button
                onClick={onAnalyzeAI}
                disabled={isAnalyzing || rateLimitWaitSeconds > 0}
                className="text-xs font-bold px-3 py-1.5 rounded-xl bg-indigo-600 hover:bg-indigo-700 text-white shadow-2xs transition flex items-center gap-1.5 disabled:opacity-50 cursor-pointer"
                title={
                  rateLimitWaitSeconds > 0
                    ? `Đã hết lượt phân tích. Chờ ${describeRetryAfter(rateLimitWaitSeconds)} rồi thử lại.`
                    : "Phân tích AI để phân đoạn video"
                }
              >
                {isAnalyzing ? (
                  <>
                    <Loader2 className="w-3.5 h-3.5 animate-spin" />
                    <span>Đang phân tích...</span>
                  </>
                ) : rateLimitWaitSeconds > 0 ? (
                  <>
                    <TimerIcon className="w-3.5 h-3.5 text-amber-200" />
                    <span>Chờ {describeRetryAfter(rateLimitWaitSeconds)}</span>
                  </>
                ) : (
                  <>
                    <Sparkles className="w-3.5 h-3.5 text-amber-300" />
                    <span>Phân tích AI</span>
                  </>
                )}
              </button>
            )}
          </div>
        </div>
      )}

      {/* Chat Messages Body */}
      <div className="flex-1 p-4 overflow-y-auto space-y-3.5 bg-transparent min-h-0">
        {messages.map((msg) => {
          const isUser = msg.sender === "user";
          return (
            <div
              key={msg.id}
              className={`flex flex-col ${isUser ? "items-end" : "items-start"}`}
            >
              <div
                className={`text-[15px] sm:text-base leading-relaxed max-w-[92%] rounded-2xl p-4 shadow-2xs ${
                  isUser
                    ? "bg-indigo-600 text-white rounded-tr-xs font-medium"
                    : "bg-white/90 dark:bg-slate-900/85 text-slate-800 dark:text-slate-100 border border-slate-200/80 dark:border-white/10 rounded-tl-xs shadow-xs"
                }`}
              >
                {!isUser && msg.provider && (
                  <div className="text-xs sm:text-[13px] font-bold text-indigo-600 dark:text-indigo-400 mb-1.5 flex items-center gap-1.5">
                    <span className="w-2 h-2 rounded-full bg-indigo-500" />
                    <span>{msg.provider}</span>
                  </div>
                )}
                <div className="whitespace-pre-wrap">{msg.text}</div>

                {/* Cảnh báo nếu AI đề xuất thao tác không hợp lệ trên timeline */}
                {!isUser && msg.rejectedReasons && msg.rejectedReasons.length > 0 && (
                  <div className="mt-3 rounded-xl border border-amber-300/80 dark:border-amber-500/40 bg-amber-50/90 dark:bg-amber-950/40 p-2.5 text-xs text-amber-900 dark:text-amber-200 space-y-1">
                    <div className="font-bold flex items-center gap-1.5">
                      <AlertTriangle className="w-3.5 h-3.5 shrink-0" />
                      <span>Không thể tự động tạo thao tác:</span>
                    </div>
                    {msg.rejectedReasons.map((reason, rIdx) => (
                      <div key={rIdx}>• {reason}</div>
                    ))}
                  </div>
                )}

                {/* Nút nhảy tới mốc thời gian (read-only) */}
                {!isUser && msg.seekActions && msg.seekActions.length > 0 && onSeek && (
                  <div className="mt-2.5 flex flex-wrap gap-1.5">
                    {msg.seekActions.map((seek, sIdx) => (
                      <button
                        key={sIdx}
                        type="button"
                        onClick={() => onSeek(seek.time)}
                        className="inline-flex items-center gap-1.5 text-xs font-semibold px-2.5 py-1 rounded-lg bg-indigo-50 hover:bg-indigo-100 dark:bg-indigo-950/60 dark:hover:bg-indigo-900/60 text-indigo-700 dark:text-indigo-300 border border-indigo-200/80 dark:border-indigo-700/50 transition cursor-pointer"
                        title={`Tua tới ${formatTime(seek.time)}`}
                      >
                        <Clock className="w-3 h-3" />
                        <span>
                          {formatTime(seek.time)}
                          {seek.label ? ` · ${seek.label}` : ""}
                        </span>
                      </button>
                    ))}
                  </div>
                )}

                {/* Thẻ xác nhận hành động (Propose -> Confirm -> Execute) */}
                {!isUser && msg.proposedActions && msg.proposedActions.length > 0 && (
                  <div className="mt-3 rounded-xl border border-indigo-200/90 dark:border-indigo-500/30 bg-indigo-50/60 dark:bg-indigo-950/30 p-3 space-y-2.5">
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-xs font-bold text-indigo-900 dark:text-indigo-200 uppercase tracking-wide">
                        {msg.proposalStatus === "applied"
                          ? "Thao tác trên timeline"
                          : "Đề xuất chỉnh sửa timeline"}
                      </span>
                      <span
                        className={`text-[11px] font-bold px-2 py-0.5 rounded-full ${
                          msg.proposalStatus === "applied"
                            ? "bg-emerald-100 text-emerald-700 dark:bg-emerald-900/50 dark:text-emerald-300"
                            : msg.proposalStatus === "failed"
                            ? "bg-rose-100 text-rose-700 dark:bg-rose-900/50 dark:text-rose-300"
                            : msg.proposalStatus === "cancelled" || msg.proposalStatus === "superseded"
                            ? "bg-slate-200 text-slate-600 dark:bg-slate-800 dark:text-slate-300"
                            : "bg-amber-100 text-amber-800 dark:bg-amber-900/50 dark:text-amber-300"
                        }`}
                      >
                        {msg.proposalStatus === "applied"
                          ? "✓ Đã áp dụng"
                          : msg.proposalStatus === "failed"
                          ? "Không thể áp dụng"
                          : msg.proposalStatus === "cancelled"
                          ? "Đã hủy"
                          : msg.proposalStatus === "superseded"
                          ? "Đã thay thế"
                          : "Chờ xác nhận"}
                      </span>
                    </div>

                    <div className="space-y-2">
                      {resolveProposalPreviews(
                        msg.proposedActions,
                        segments,
                        msg.proposalStatus,
                        msg.actionPreviews
                      ).map((preview, pIdx) => (
                        <div
                          key={pIdx}
                          className="rounded-lg bg-white/90 dark:bg-slate-900/80 border border-slate-200/80 dark:border-white/10 p-2.5 text-xs space-y-1"
                        >
                          <div className="font-bold text-slate-800 dark:text-slate-100">
                            {preview.title}
                          </div>
                          <div className="text-slate-500 dark:text-slate-400">
                            <span className="font-semibold">Trước:</span> {preview.before}
                          </div>
                          <div className="text-indigo-700 dark:text-indigo-300">
                            <span className="font-semibold">Sau:</span> {preview.after}
                          </div>
                        </div>
                      ))}
                    </div>

                    {msg.proposalNote && (
                      <div
                        className={`text-xs ${
                          msg.proposalStatus === "failed"
                            ? "text-rose-600 dark:text-rose-400 font-medium"
                            : "text-slate-600 dark:text-slate-300"
                        }`}
                      >
                        {msg.proposalNote}
                      </div>
                    )}

                    {msg.proposalStatus === "pending" && (
                      <div className="flex flex-wrap items-center gap-2 pt-0.5">
                        <button
                          type="button"
                          onClick={() => handleConfirmProposal(msg.id)}
                          disabled={isLoading}
                          className="inline-flex items-center gap-1.5 text-xs font-bold px-3 py-1.5 rounded-lg bg-indigo-600 hover:bg-indigo-700 text-white shadow-2xs transition cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
                        >
                          <Check className="w-3.5 h-3.5" />
                          <span>Xác nhận thực hiện</span>
                        </button>
                        <button
                          type="button"
                          onClick={() => handleCancelProposal(msg.id)}
                          disabled={isLoading}
                          className="inline-flex items-center gap-1.5 text-xs font-bold px-3 py-1.5 rounded-lg bg-white hover:bg-slate-100 dark:bg-white/10 dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200 dark:border-white/15 transition cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
                        >
                          <X className="w-3.5 h-3.5" />
                          <span>Hủy</span>
                        </button>
                        <span className="text-[11px] text-slate-400 dark:text-slate-500">
                          hoặc nhắn &ldquo;ok&rdquo; / &ldquo;hủy&rdquo;
                        </span>
                      </div>
                    )}

                    {canUndoAppliedProposal({
                      msgId: msg.id,
                      proposalStatus: msg.proposalStatus,
                      appliedSegmentsFingerprint: msg.appliedSegmentsFingerprint,
                      lastAppliedMsgId,
                      currentSegmentsFingerprint,
                      canUndo,
                    }) &&
                      onUndo && (
                        <div className="pt-0.5">
                          <button
                            type="button"
                            onClick={() => handleUndoProposal(msg.id)}
                            className="inline-flex items-center gap-1.5 text-xs font-bold px-2.5 py-1 rounded-lg bg-white hover:bg-slate-100 dark:bg-white/10 dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200 dark:border-white/15 transition cursor-pointer"
                          >
                            <RotateCcw className="w-3.5 h-3.5" />
                            <span>Hoàn tác (Undo)</span>
                          </button>
                        </div>
                      )}
                  </div>
                )}
              </div>
            </div>
          );
        })}

        {/* Loading Bubble */}
        {isLoading && (
          <div className="flex flex-col items-start animate-in fade-in duration-150">
            <div className="bg-white/90 dark:bg-slate-900/85 text-slate-700 dark:text-slate-200 border border-slate-200/80 dark:border-white/10 rounded-2xl rounded-tl-xs p-3.5 shadow-xs flex items-center gap-2.5 text-sm">
              <Loader2 className="w-4 h-4 text-indigo-600 dark:text-indigo-400 animate-spin" />
              <span className="text-sm text-slate-500 dark:text-slate-400 italic">
                Trợ lý AI đang suy nghĩ...
              </span>
            </div>
          </div>
        )}

        {/* Quick Action Suggestion Chips */}
        <div className="pt-2 flex flex-wrap gap-2">
          <button
            type="button"
            onClick={handleSuggestMerge}
            disabled={isLoading}
            className="text-xs sm:text-[13px] font-bold px-3.5 py-2 rounded-xl bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200/80 dark:border-white/10 shadow-2xs hover:border-indigo-400 hover:text-indigo-600 dark:hover:text-indigo-300 transition cursor-pointer disabled:opacity-50"
          >
            Gợi ý gộp đoạn ngắn
          </button>
          <button
            type="button"
            onClick={handleSuggestSplit}
            disabled={isLoading}
            className="text-xs sm:text-[13px] font-bold px-3.5 py-2 rounded-xl bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200/80 dark:border-white/10 shadow-2xs hover:border-indigo-400 hover:text-indigo-600 dark:hover:text-indigo-300 transition cursor-pointer disabled:opacity-50"
          >
            Gợi ý tách đoạn hiện tại
          </button>
          <button
            type="button"
            onClick={handleSummarizeVideo}
            disabled={isLoading}
            className="text-xs sm:text-[13px] font-bold px-3.5 py-2 rounded-xl bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200/80 dark:border-white/10 shadow-2xs hover:border-indigo-400 hover:text-indigo-600 dark:hover:text-indigo-300 transition cursor-pointer disabled:opacity-50"
          >
            Tóm tắt video
          </button>
        </div>

        <div ref={messagesEndRef} />
      </div>

      {/* Input Form at Bottom */}
      <div className="p-3.5 border-t border-slate-200/80 dark:border-white/10 bg-white/60 dark:bg-black/40 backdrop-blur-md shrink-0">
        <form
          onSubmit={handleSendMessage}
          className="flex items-center gap-2.5 bg-white/90 dark:bg-white/10 border border-slate-200/80 dark:border-white/10 rounded-2xl px-3.5 py-2 focus-within:border-indigo-500 focus-within:ring-2 focus-within:ring-indigo-100 dark:focus-within:ring-indigo-900/50 transition"
        >
          <input
            type="text"
            value={inputText}
            onChange={(e) => setInputText(e.target.value)}
            disabled={isLoading}
            placeholder="Hỏi Trợ lý AI về video..."
            className="flex-1 text-[15px] sm:text-base bg-transparent outline-none text-slate-800 dark:text-slate-100 placeholder:text-slate-400 dark:placeholder:text-slate-500 py-1.5 disabled:opacity-50"
          />
          <button
            type="submit"
            disabled={!inputText.trim() || isLoading}
            className="w-10 h-10 rounded-xl bg-indigo-600 hover:bg-indigo-700 text-white flex items-center justify-center transition disabled:opacity-40 disabled:cursor-not-allowed shadow-xs shrink-0 cursor-pointer"
            title="Gửi yêu cầu (Enter)"
          >
            <Send className="w-4 h-4 ml-0.5" />
          </button>
        </form>
      </div>
    </aside>
  );
};
