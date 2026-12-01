"use client";

/**
 * Kênh nhận tiến độ thật của pipeline video (F10 FR-7).
 *
 * Không dùng `EventSource` mặc định để tự kết nối lại, vì vé SSE dùng một lần
 * (AD-4): URL cũ mang vé đã tiêu thụ nên mọi lần thử lại đều 401. Hook phải
 * đóng kết nối cũ, xin vé mới rồi mở kết nối mới.
 */

import { useCallback, useEffect, useRef, useState } from "react";
import { requestAuthTicket } from "./http";

export type VideoStatus =
  | "UPLOADING"
  | "UPLOADED"
  | "TRANSCRIBING"
  | "TRANSCRIBED"
  | "ANALYZING"
  | "READY"
  | "REVIEWED"
  | "PUBLISHED"
  | "FAILED";

export interface VideoEventsState {
  status: VideoStatus | null;
  percent: number;
  stage: string | null;
  message: string;
  error: { code: string; message: string; retryable: boolean } | null;
  connected: boolean;
}

const INITIAL: VideoEventsState = {
  status: null,
  percent: 0,
  stage: null,
  message: "",
  error: null,
  connected: false,
};

/** Backoff 1 → 2 → 4 → … tối đa 30 giây (FR-7). */
function backoffMs(attempt: number): number {
  return Math.min(30_000, 1000 * 2 ** Math.min(attempt, 5));
}

export function useVideoEvents(videoId: number | null, enabled = true): VideoEventsState {
  const [state, setState] = useState<VideoEventsState>(INITIAL);
  const esRef = useRef<EventSource | null>(null);
  const retryRef = useRef(0);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const closedRef = useRef(false);

  const cleanup = useCallback(() => {
    if (timerRef.current) {
      clearTimeout(timerRef.current);
      timerRef.current = null;
    }
    if (esRef.current) {
      esRef.current.close();
      esRef.current = null;
    }
  }, []);

  useEffect(() => {
    if (!enabled || videoId == null) {
      cleanup();
      setState(INITIAL);
      return;
    }

    closedRef.current = false;
    retryRef.current = 0;

    const open = async () => {
      if (closedRef.current) return;
      cleanup();

      let ticket: string | null;
      try {
        // Dùng lại requestAuthTicket: nó đã lo gắn Authorization và refresh khi
        // token hết hạn, và gửi đúng tên trường resource_id mà backend đọc.
        ticket = await requestAuthTicket("SSE", String(videoId));
        if (!ticket) {
          throw new Error("Không lấy được vé xem tiến độ.");
        }
      } catch (err) {
        // Không lấy được vé thì thử lại sau, không bỏ cuộc: người dùng có thể
        // vừa hết phiên và đăng nhập lại.
        setState((prev) => ({
          ...prev,
          connected: false,
          message: err instanceof Error ? err.message : "Không lấy được vé xem tiến độ.",
        }));
        timerRef.current = setTimeout(open, backoffMs(retryRef.current++));
        return;
      }

      if (closedRef.current) return;

      const url = `/api/v1/videos/${videoId}/events?ticket=${encodeURIComponent(ticket)}`;
      const es = new EventSource(url);
      esRef.current = es;

      es.addEventListener("open", () => {
        retryRef.current = 0;
        setState((prev) => ({ ...prev, connected: true }));
      });

      es.addEventListener("status", (ev) => {
        const data = JSON.parse((ev as MessageEvent).data) as {
          status: VideoStatus;
          percent?: number;
        };
        setState((prev) => ({
          ...prev,
          status: data.status,
          percent: typeof data.percent === "number" ? data.percent : prev.percent,
          connected: true,
        }));
      });

      es.addEventListener("progress", (ev) => {
        const data = JSON.parse((ev as MessageEvent).data) as {
          stage: string;
          percent: number;
          message: string;
        };
        setState((prev) => ({
          ...prev,
          stage: data.stage,
          percent: Math.max(prev.percent, data.percent),
          message: data.message || prev.message,
          connected: true,
        }));
      });

      es.addEventListener("error", (ev) => {
        // Hai loại "error" khác nhau: MessageEvent là lỗi nghiệp vụ do server gửi,
        // còn Event lỗi kết nối không có .data. Không phân biệt thì lỗi mạng bị
        // hiển thị như lỗi xử lý video.
        if ((ev as MessageEvent).data) {
          const data = JSON.parse((ev as MessageEvent).data) as {
            code: string;
            message: string;
            retryable: boolean;
          };
          setState((prev) => ({ ...prev, error: data, connected: false }));
          cleanup();
          return;
        }
        // Lỗi kết nối: vé đã dùng nên phải xin vé mới, không mở lại URL cũ.
        cleanup();
        setState((prev) => ({ ...prev, connected: false }));
        if (!closedRef.current) {
          timerRef.current = setTimeout(open, backoffMs(retryRef.current++));
        }
      });

      es.addEventListener("done", (ev) => {
        const data = JSON.parse((ev as MessageEvent).data) as { status: VideoStatus };
        setState((prev) => ({
          ...prev,
          status: data.status,
          percent: 100,
          message: "Xử lý xong",
          connected: false,
        }));
        cleanup();
      });
    };

    void open();

    return () => {
      closedRef.current = true;
      cleanup();
    };
  }, [videoId, enabled, cleanup]);

  return state;
}
