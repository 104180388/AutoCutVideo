import fs from "node:fs";
import path from "node:path";
import { resolveProjectRootDir } from "./groqEnv.ts";

export type ChatLogLevel = "INFO" | "WARN" | "ERROR";

export type ChatErrorCode =
  | "TOOL_USE_FAILED"
  | "RATE_LIMIT"
  | "API_KEY_ERROR"
  | "CONTEXT_LIMIT"
  | "SERVER_ERROR"
  | "HTTP_ERROR"
  | "TIMEOUT"
  | "NETWORK_ERROR";

export interface GroqUsageMetrics {
  finishReason: string;
  truncated: boolean;
  promptTokens?: number;
  completionTokens?: number;
  reasoningTokens?: number;
  totalTokens?: number;
  remainingRequests?: string;
  remainingTokens?: string;
}

export interface WriteChatLogOptions {
  projectRoot?: string;
  echoConsole?: boolean;
  maxBytes?: number;
}

const DEFAULT_MAX_LOG_BYTES = 2 * 1024 * 1024; // 2 MB
const SECRET_PATTERN =
  /(Bearer\s+[A-Za-z0-9._-]+|gsk_[A-Za-z0-9_-]{8,}|sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{12,})/gi;

export function resolveChatLogPath(projectRoot: string = resolveProjectRootDir()): string {
  return path.join(projectRoot, "logs", "chatbot.log");
}

export function sanitizeLogText(text: string, maxLen = 180): string {
  const collapsed = String(text || "")
    .replace(SECRET_PATTERN, "[REDACTED]")
    .replace(/[\r\n\t]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();

  if (collapsed.length <= maxLen) return collapsed;
  return `${collapsed.slice(0, Math.max(0, maxLen - 3))}...`;
}

export function classifyChatError(params: {
  status?: number;
  errorBody?: string;
  error?: unknown;
}): ChatErrorCode {
  const status = params.status;
  const bodyLower = (params.errorBody || "").toLowerCase();

  if (
    bodyLower.includes("tool_use_failed") ||
    bodyLower.includes("tool choice is none")
  ) {
    return "TOOL_USE_FAILED";
  }

  if (
    status === 429 ||
    bodyLower.includes("rate_limit") ||
    bodyLower.includes("tokens per minute") ||
    bodyLower.includes("requests per day") ||
    bodyLower.includes("quota")
  ) {
    return "RATE_LIMIT";
  }

  if (
    status === 401 ||
    status === 403 ||
    bodyLower.includes("invalid api key") ||
    bodyLower.includes("unauthorized")
  ) {
    return "API_KEY_ERROR";
  }

  if (
    status === 413 ||
    bodyLower.includes("context_length") ||
    bodyLower.includes("maximum context length") ||
    bodyLower.includes("too many tokens")
  ) {
    return "CONTEXT_LIMIT";
  }

  if (typeof status === "number" && status >= 500) {
    return "SERVER_ERROR";
  }

  if (typeof status === "number" && status >= 400) {
    return "HTTP_ERROR";
  }

  if (
    params.error instanceof Error &&
    (params.error.name === "TimeoutError" || params.error.name === "AbortError")
  ) {
    return "TIMEOUT";
  }

  return "NETWORK_ERROR";
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function readOptionalNumber(record: Record<string, unknown> | undefined, key: string): number | undefined {
  if (!record) return undefined;
  const val = record[key];
  return typeof val === "number" && Number.isFinite(val) ? val : undefined;
}

export function extractGroqUsageMetrics(
  payload: unknown,
  headers?: Headers
): GroqUsageMetrics {
  const data = isRecord(payload) ? payload : {};
  const choices = Array.isArray(data.choices) ? data.choices : [];
  const firstChoice = isRecord(choices[0]) ? choices[0] : {};
  const finishReason =
    typeof firstChoice.finish_reason === "string" && firstChoice.finish_reason.trim()
      ? firstChoice.finish_reason.trim()
      : "unknown";

  const usage = isRecord(data.usage) ? data.usage : undefined;
  const completionDetails =
    usage && isRecord(usage.completion_tokens_details)
      ? usage.completion_tokens_details
      : undefined;

  return {
    finishReason,
    truncated: finishReason === "length",
    promptTokens: readOptionalNumber(usage, "prompt_tokens"),
    completionTokens: readOptionalNumber(usage, "completion_tokens"),
    reasoningTokens: readOptionalNumber(completionDetails, "reasoning_tokens"),
    totalTokens: readOptionalNumber(usage, "total_tokens"),
    remainingRequests: headers?.get("x-ratelimit-remaining-requests") || undefined,
    remainingTokens: headers?.get("x-ratelimit-remaining-tokens") || undefined,
  };
}

export function formatChatLogLine(
  level: ChatLogLevel,
  tag: string,
  detail: string,
  now: Date = new Date()
): string {
  const safeDetail = sanitizeLogText(detail, 500);
  return `${now.toISOString()} - AutoCut.Chatbot - ${level} - [${tag}] ${safeDetail}`;
}

function rotateLogIfNeeded(logPath: string, maxBytes: number): void {
  let size = 0;
  try {
    size = fs.statSync(logPath).size;
  } catch {
    return;
  }
  if (size <= maxBytes) return;

  const backupPath = `${logPath}.1`;
  try {
    fs.renameSync(logPath, backupPath);
  } catch {
    // Request song song khác vừa xoay xong file log -> bỏ qua an toàn, không xóa/ghi đè mất bản .1
  }
}

/**
 * Ghi log 1 dòng chuẩn giống backend (`AutoCut.Chatbot`) vào `logs/chatbot.log` và console server.
 * An toàn trong môi trường filesystem read-only (không bao giờ ném lỗi làm hỏng request chat).
 */
export function writeChatLog(
  level: ChatLogLevel,
  tag: string,
  detail: string,
  options: WriteChatLogOptions = {}
): string {
  const line = formatChatLogLine(level, tag, detail);
  const echoConsole = options.echoConsole !== false;

  if (echoConsole) {
    if (level === "ERROR") {
      console.error(line);
    } else if (level === "WARN") {
      console.warn(line);
    } else {
      console.info(line);
    }
  }

  try {
    const logPath = resolveChatLogPath(options.projectRoot);
    fs.mkdirSync(path.dirname(logPath), { recursive: true });
    rotateLogIfNeeded(logPath, options.maxBytes ?? DEFAULT_MAX_LOG_BYTES);
    fs.appendFileSync(logPath, `${line}\n`, "utf-8");
  } catch {
    // Môi trường serverless/read-only không ghi file cục bộ: vẫn giữ log console ở trên
  }

  return line;
}
