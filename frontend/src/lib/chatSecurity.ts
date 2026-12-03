import crypto from "node:crypto";
import type {
  ChatJoinedVideoContext,
  ChatSegmentContext,
  ChatSentenceContext,
  ChatVideoContext,
} from "./chatActions.ts";

const EXPECTED_ISSUER = "autocut-api";
const MIN_SECRET_BYTES = 32;
const MAX_HISTORY_MESSAGES = 6;
const MAX_OLD_MESSAGE_CHARS = 240;
const MAX_LAST_MESSAGE_CHARS = 2000;
const MAX_SEGMENTS = 500;
const MAX_TRANSCRIPT_LINES = 5000;
const MAX_JOINED_VIDEOS = 50;

export interface SanitizedChatMessage {
  role: "user" | "assistant";
  content: string;
}

export type SanitizedChatRequestResult =
  | {
      ok: true;
      messages: SanitizedChatMessage[];
      apiKey?: string;
      videoContext?: ChatVideoContext;
    }
  | { ok: false; error: string };

export function isValidJwtSecret(secret: string | null | undefined): boolean {
  return Buffer.byteLength((secret || "").trim(), "utf-8") >= MIN_SECRET_BYTES;
}

export type ChatAuthResult =
  | {
      ok: true;
      userId: string;
      email?: string;
      role?: string;
    }
  | {
      ok: false;
      code: "MISSING_TOKEN" | "INVALID_TOKEN" | "EXPIRED_TOKEN";
    };

export interface RateLimitCheckResult {
  allowed: boolean;
  remaining: number;
  retryAfterSec: number;
}

export interface SlidingWindowRateLimiterOptions {
  maxRequests: number;
  windowMs: number;
  maxTrackedKeys?: number;
}

function decodeBase64UrlJson(segment: string): Record<string, unknown> | null {
  try {
    const raw = Buffer.from(segment, "base64url").toString("utf-8");
    const parsed: unknown = JSON.parse(raw);
    if (typeof parsed === "object" && parsed !== null && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
    return null;
  } catch {
    return null;
  }
}

/**
 * Xác thực Access Token JWT (HS256, iss="autocut-api") do Spring Boot JwtService phát hành
 * bằng `node:crypto` thuần (so sánh chữ ký hằng thời gian `timingSafeEqual`).
 */
export function verifyChatAuthToken(
  authHeader: string | null | undefined,
  jwtSecret: string,
  nowMs: number = Date.now()
): ChatAuthResult {
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return { ok: false, code: "MISSING_TOKEN" };
  }

  const token = authHeader.slice(7).trim();
  if (!token) {
    return { ok: false, code: "MISSING_TOKEN" };
  }

  const secretBuf = Buffer.from((jwtSecret || "").trim(), "utf-8");
  if (!isValidJwtSecret(jwtSecret)) {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  const parts = token.split(".");
  if (parts.length !== 3 || !parts[0] || !parts[1] || !parts[2]) {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  const [encodedHeader, encodedPayload, encodedSig] = parts;
  const header = decodeBase64UrlJson(encodedHeader);
  if (!header || header.alg !== "HS256") {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  let providedSig: Buffer;
  try {
    providedSig = Buffer.from(encodedSig, "base64url");
  } catch {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  const expectedSig = crypto
    .createHmac("sha256", secretBuf)
    .update(`${encodedHeader}.${encodedPayload}`)
    .digest();

  if (
    providedSig.length !== expectedSig.length ||
    !crypto.timingSafeEqual(providedSig, expectedSig)
  ) {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  const payload = decodeBase64UrlJson(encodedPayload);
  if (!payload) {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  if (payload.iss !== EXPECTED_ISSUER) {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  const sub = typeof payload.sub === "string" ? payload.sub.trim() : "";
  const exp = typeof payload.exp === "number" && Number.isFinite(payload.exp) ? payload.exp : 0;
  if (!sub || exp <= 0) {
    return { ok: false, code: "INVALID_TOKEN" };
  }

  const nowSec = Math.floor(nowMs / 1000);
  if (exp <= nowSec) {
    return { ok: false, code: "EXPIRED_TOKEN" };
  }

  return {
    ok: true,
    userId: sub,
    email: typeof payload.email === "string" ? payload.email : undefined,
    role: typeof payload.role === "string" ? payload.role : undefined,
  };
}

/**
 * Trích xuất IP khách hàng từ reverse-proxy headers để ghi log/dự phòng rate limit.
 */
export function resolveClientIp(headers: Headers): string {
  const forwarded = headers.get("x-forwarded-for");
  if (forwarded) {
    const first = forwarded.split(",")[0]?.trim();
    if (first) return first;
  }
  const realIp = headers.get("x-real-ip")?.trim();
  return realIp || "unknown";
}

/**
 * Bộ giới hạn tần suất theo cửa sổ trượt (in-memory) tránh lạm dụng quota API và spam log.
 */
export class SlidingWindowRateLimiter {
  private readonly maxRequests: number;
  private readonly windowMs: number;
  private readonly maxTrackedKeys: number;
  private readonly buckets = new Map<string, number[]>();

  constructor(options: SlidingWindowRateLimiterOptions) {
    this.maxRequests = Math.max(1, options.maxRequests);
    this.windowMs = Math.max(1_000, options.windowMs);
    this.maxTrackedKeys = Math.max(50, options.maxTrackedKeys ?? 500);
  }

  check(key: string, nowMs: number = Date.now()): RateLimitCheckResult {
    const cutoff = nowMs - this.windowMs;
    const existing = this.buckets.get(key) || [];
    const active = existing.filter((ts) => ts > cutoff);

    if (active.length >= this.maxRequests) {
      this.buckets.set(key, active);
      const oldest = active[0];
      const retryAfterSec = Math.max(1, Math.ceil((oldest + this.windowMs - nowMs) / 1000));
      return { allowed: false, remaining: 0, retryAfterSec };
    }

    active.push(nowMs);
    this.buckets.set(key, active);

    if (this.buckets.size > this.maxTrackedKeys) {
      this.prune(cutoff);
    }

    return {
      allowed: true,
      remaining: Math.max(0, this.maxRequests - active.length),
      retryAfterSec: 0,
    };
  }

  private prune(cutoff: number): void {
    this.buckets.forEach((timestamps, key) => {
      const active = timestamps.filter((ts) => ts > cutoff);
      if (active.length === 0) {
        this.buckets.delete(key);
      } else {
        this.buckets.set(key, active);
      }
    });
  }
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function toOptionalFiniteNumber(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined;
}

function sanitizeVideoContext(raw: unknown): ChatVideoContext | undefined {
  if (!isPlainRecord(raw)) return undefined;

  const segments: ChatSegmentContext[] = [];
  if (Array.isArray(raw.segments)) {
    for (const item of raw.segments) {
      if (segments.length >= MAX_SEGMENTS) break;
      if (!isPlainRecord(item)) continue;
      const id = typeof item.id === "string" ? item.id.trim() : "";
      const topic = typeof item.topic === "string" ? item.topic : "";
      const start = toOptionalFiniteNumber(item.start);
      const end = toOptionalFiniteNumber(item.end);
      if (!id || start === undefined || end === undefined || start < 0 || end <= start) continue;
      const videoIndex = toOptionalFiniteNumber(item.videoIndex);
      segments.push({
        id,
        topic,
        start,
        end,
        ...(videoIndex !== undefined ? { videoIndex } : {}),
      });
    }
  }

  const transcript: ChatSentenceContext[] = [];
  if (Array.isArray(raw.transcript)) {
    for (const item of raw.transcript) {
      if (transcript.length >= MAX_TRANSCRIPT_LINES) break;
      if (!isPlainRecord(item)) continue;
      const id = typeof item.id === "string" ? item.id.trim() : "";
      const text = typeof item.text === "string" ? item.text : "";
      const start = toOptionalFiniteNumber(item.start);
      const end = toOptionalFiniteNumber(item.end);
      if (!id || start === undefined || end === undefined || start < 0 || end < start) continue;
      transcript.push({ id, start, end, text });
    }
  }

  const joinedVideos: ChatJoinedVideoContext[] = [];
  if (Array.isArray(raw.joinedVideos)) {
    for (const item of raw.joinedVideos) {
      if (joinedVideos.length >= MAX_JOINED_VIDEOS) break;
      if (!isPlainRecord(item)) continue;
      const startOffset = toOptionalFiniteNumber(item.startOffset);
      const endOffset = toOptionalFiniteNumber(item.endOffset);
      if (
        startOffset === undefined ||
        endOffset === undefined ||
        startOffset < 0 ||
        endOffset <= startOffset
      ) {
        continue;
      }
      joinedVideos.push({
        startOffset,
        endOffset,
        ...(typeof item.title === "string" ? { title: item.title } : {}),
      });
    }
  }

  return {
    videoTitle: typeof raw.videoTitle === "string" ? raw.videoTitle : undefined,
    lesson: typeof raw.lesson === "string" ? raw.lesson : undefined,
    totalDuration: toOptionalFiniteNumber(raw.totalDuration),
    currentTime: toOptionalFiniteNumber(raw.currentTime),
    activeSegmentId: typeof raw.activeSegmentId === "string" ? raw.activeSegmentId : undefined,
    segments,
    transcript,
    ...(joinedVideos.length > 0 ? { joinedVideos } : {}),
  };
}

/**
 * Chuẩn hóa và kiểm tra hợp lệ payload gửi lên `POST /api/chat`:
 * loại bỏ hoàn toàn `role: "system"` (chống prompt injection), chặn phần tử sai kiểu và giới hạn độ dài.
 */
export function sanitizeChatRequestBody(raw: unknown): SanitizedChatRequestResult {
  if (!isPlainRecord(raw) || !Array.isArray(raw.messages)) {
    return { ok: false, error: "Tin nhắn không được để trống" };
  }

  const cleaned: SanitizedChatMessage[] = [];
  for (const item of raw.messages) {
    if (!isPlainRecord(item)) continue;
    const role = item.role === "user" || item.role === "assistant" ? item.role : null;
    if (!role || typeof item.content !== "string") continue;
    const content = item.content.trim();
    if (!content) continue;
    cleaned.push({ role, content });
  }

  const recent = cleaned.slice(-MAX_HISTORY_MESSAGES).map((m, idx, arr) => {
    const isLast = idx === arr.length - 1;
    const maxLen = isLast ? MAX_LAST_MESSAGE_CHARS : MAX_OLD_MESSAGE_CHARS;
    if (m.content.length <= maxLen) return m;
    return {
      ...m,
      content: isLast ? m.content.slice(0, maxLen) : `${m.content.slice(0, maxLen - 3)}...`,
    };
  });

  if (recent.length === 0 || !recent.some((m) => m.role === "user")) {
    return { ok: false, error: "Tin nhắn không được để trống" };
  }

  const apiKey =
    typeof raw.apiKey === "string" && raw.apiKey.trim().length > 0 ? raw.apiKey.trim() : undefined;

  return {
    ok: true,
    messages: recent,
    apiKey,
    videoContext: sanitizeVideoContext(raw.videoContext),
  };
}
