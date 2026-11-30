"use client";

import React, { useState, useRef, useEffect } from "react";
import { Segment, Sentence } from "@/types";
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
} from "lucide-react";
import { describeRetryAfter, readRateLimitError } from "@/lib/rateLimitFeedback";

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
}

export type AiProvider = "groq" | "gemini" | "chatgpt" | "claude";

interface AiAssistantChatPanelProps {
  segments: Segment[];
  videoTitle: string;
  activeSegmentId?: string;
  sentences?: Sentence[];
  isAnalyzing?: boolean;
  /** F06 — số giây còn phải chờ sau khi bị 429; nút Phân tích AI bị khoá tới khi hết. */
  rateLimitWaitSeconds?: number;
  onAnalyzeAI?: () => void;
  onReAnalyzeAI?: () => void;
  onMergeSegments?: (segIndex1: number, segIndex2: number) => void;
  onSplitSegment?: (segId: string) => void;
  onOpenSegmentDetail?: (segment: Segment, index: number) => void;
}

const AI_MODELS: { id: AiProvider; name: string; badge: string; iconBg: string }[] = [
  { id: "groq", name: "Groq Llama", badge: "Siêu tốc", iconBg: "bg-orange-500" },
  { id: "gemini", name: "Gemini", badge: "Google", iconBg: "bg-blue-500" },
  { id: "chatgpt", name: "ChatGPT", badge: "OpenAI", iconBg: "bg-emerald-600" },
  { id: "claude", name: "Claude AI", badge: "Anthropic", iconBg: "bg-purple-600" },
];

export const AiAssistantChatPanel: React.FC<AiAssistantChatPanelProps> = ({
  segments,
  videoTitle,
  sentences = [],
  isAnalyzing = false,
  rateLimitWaitSeconds = 0,
  onAnalyzeAI,
  onReAnalyzeAI,
  onMergeSegments,
}) => {
  const [selectedModel, setSelectedModel] = useState<AiProvider>("groq");
  const [isModelDropdownOpen, setIsModelDropdownOpen] = useState(false);
  const dropdownRef = useRef<HTMLDivElement>(null);

  const [messages, setMessages] = useState<ChatMessage[]>([
    {
      id: "msg_1",
      sender: "bot",
      text: `Xin chào! Mình là Trợ lý AI AutoCut. Mình đã phân tích video "${videoTitle || "hiện tại"}" và chia thành ${segments.length} phân đoạn. Bạn muốn chỉnh sửa, tóm tắt hay gộp phân đoạn nào?`,
      provider: "Groq Llama",
    },
  ]);

  const prevVideoTitleRef = useRef(videoTitle);
  useEffect(() => {
    if (videoTitle && videoTitle !== prevVideoTitleRef.current) {
      prevVideoTitleRef.current = videoTitle;
      setMessages([
        {
          id: `msg_${Date.now()}`,
          sender: "bot",
          text: `Xin chào! Mình là Trợ lý AI AutoCut. Đã nạp video "${videoTitle}" (${segments.length} phân đoạn). Bạn muốn chỉnh sửa, tóm tắt hay gộp phân đoạn nào?`,
          provider: "Groq Llama",
        },
      ]);
    }
  }, [videoTitle, segments.length]);

  const [inputText, setInputText] = useState("");
  const [isLoading, setIsLoading] = useState(false);
  const messagesEndRef = useRef<HTMLDivElement>(null);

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

  // Close dropdown on outside click
  useEffect(() => {
    const handleClickOutside = (e: MouseEvent) => {
      if (dropdownRef.current && !dropdownRef.current.contains(e.target as Node)) {
        setIsModelDropdownOpen(false);
      }
    };
    document.addEventListener("mousedown", handleClickOutside);
    return () => document.removeEventListener("mousedown", handleClickOutside);
  }, []);

  // Xác nhận gộp phân đoạn 2 và 3
  const handleConfirmMerge = () => {
    if (onMergeSegments) {
      onMergeSegments(1, 2);
    }
    setMessages((prev) => [
      ...prev,
      {
        id: `user_${Date.now()}`,
        sender: "user",
        text: "Xác nhận gộp phân đoạn 2 và 3",
      },
      {
        id: `bot_${Date.now()}`,
        sender: "bot",
        text: "✓ Đã gộp thành công phân đoạn #2 và #3 thành một clip trên timeline!",
        provider: AI_MODELS.find((m) => m.id === selectedModel)?.name,
      },
    ]);
  };

  // Tách thêm phân đoạn
  const handleSplitMore = () => {
    setMessages((prev) => [
      ...prev,
      {
        id: `user_${Date.now()}`,
        sender: "user",
        text: "Tách thêm phân đoạn",
      },
      {
        id: `bot_${Date.now()}`,
        sender: "bot",
        text: "Bạn hãy kéo con trỏ Playhead đỏ trên thanh timeline đến vị trí mong muốn, sau đó bấm nút 'Cắt' ✂ trên thanh công cụ nhé!",
        provider: AI_MODELS.find((m) => m.id === selectedModel)?.name,
      },
    ]);
  };

  // Tóm tắt video
  const handleSummarizeVideo = () => {
    sendPromptToAi("Tóm tắt các phân đoạn chính và nội dung quan trọng của video này giúp tôi.");
  };

  // Gửi tin nhắn thực tế qua API /api/chat
  const sendPromptToAi = async (promptText: string) => {
    const trimmed = promptText.trim();
    if (!trimmed || isLoading) return;

    const userMsg: ChatMessage = {
      id: `user_${Date.now()}`,
      sender: "user",
      text: trimmed,
    };

    const currentHistory = [...messages, userMsg];
    setMessages(currentHistory);
    setInputText("");
    setIsLoading(true);

    try {
      const resp = await fetch("/api/chat", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          messages: currentHistory.map((m) => ({
            role: m.sender === "user" ? "user" : "assistant",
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
        }),
      });

      if (!resp.ok) {
        // F06 — 429 phải nói rõ là bị giới hạn và còn bao lâu, không phải "mất mạng".
        const limited = await readRateLimitError(resp);
        if (limited) {
          throw new RateLimitedInChat(limited.message);
        }
        throw new Error(`Mã lỗi HTTP: ${resp.status}`);
      }

      const data = await resp.json();
      const botReply = data.reply || "Xin lỗi, hiện tại mình chưa nhận được phản hồi từ mô hình AI.";

      setMessages((prev) => [
        ...prev,
        {
          id: `bot_${Date.now()}`,
          sender: "bot",
          text: botReply,
          provider: data.provider || AI_MODELS.find((m) => m.id === selectedModel)?.name,
        },
      ]);
    } catch (err) {
      // F06 — bị giới hạn thì hiện tin nhắn hệ thống đúng câu spec yêu cầu, tách
      // khỏi nhánh "mất kết nối" để người dùng không đi kiểm tra mạng vô ích.
      const rateLimited = err instanceof RateLimitedInChat;
      setMessages((prev) => [
        ...prev,
        {
          id: `bot_${Date.now()}`,
          sender: "bot",
          text: rateLimited
            ? `⏳ Bạn đã gửi quá nhiều tin nhắn, vui lòng chờ rồi thử lại. (${(err as Error).message})`
            : `⚠️ Không thể kết nối tới mô hình ${
                AI_MODELS.find((m) => m.id === selectedModel)?.name
              }. Bạn vui lòng kiểm tra lại kết nối mạng hoặc đổi sang mô hình AI khác ở góc trên nhé!`,
          provider: rateLimited ? "Hệ thống" : undefined,
        },
      ]);
    } finally {
      setIsLoading(false);
    }
  };

  const handleSendMessage = (e?: React.FormEvent) => {
    if (e) e.preventDefault();
    sendPromptToAi(inputText);
  };

  const currentModelObj = AI_MODELS.find((m) => m.id === selectedModel) || AI_MODELS[0];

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

      {/* Header: Trợ lý AI & Model Selector Dropdown */}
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
                {AI_MODELS.map((item) => (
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
                    }`}
                  >
                    <div className="flex items-center gap-2.5">
                      <span className={`w-2.5 h-2.5 rounded-full ${item.iconBg}`} />
                      <span className="text-xs sm:text-sm">{item.name}</span>
                    </div>
                    <span className="text-[10px] px-2 py-0.5 rounded-md bg-slate-100 dark:bg-white/10 text-slate-500 dark:text-slate-300 font-semibold">
                      {item.badge}
                    </span>
                  </button>
                ))}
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
                {currentModelObj.name} đang suy nghĩ...
              </span>
            </div>
          </div>
        )}

        {/* Quick Action Suggestion Chips */}
        <div className="pt-2 flex flex-wrap gap-2">
          <button
            onClick={handleConfirmMerge}
            className="text-xs sm:text-[13px] font-bold px-3.5 py-2 rounded-xl bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200/80 dark:border-white/10 shadow-2xs hover:border-indigo-400 hover:text-indigo-600 dark:hover:text-indigo-300 transition cursor-pointer"
          >
            Xác nhận gộp #2 & #3
          </button>
          <button
            onClick={handleSplitMore}
            className="text-xs sm:text-[13px] font-bold px-3.5 py-2 rounded-xl bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200/80 dark:border-white/10 shadow-2xs hover:border-indigo-400 hover:text-indigo-600 dark:hover:text-indigo-300 transition cursor-pointer"
          >
            Tách thêm phân đoạn
          </button>
          <button
            onClick={handleSummarizeVideo}
            className="text-xs sm:text-[13px] font-bold px-3.5 py-2 rounded-xl bg-white/80 dark:bg-white/10 hover:bg-white dark:hover:bg-white/20 text-slate-700 dark:text-slate-200 border border-slate-200/80 dark:border-white/10 shadow-2xs hover:border-indigo-400 hover:text-indigo-600 dark:hover:text-indigo-300 transition cursor-pointer"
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
            placeholder={`Hỏi ${currentModelObj.name} về video...`}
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
