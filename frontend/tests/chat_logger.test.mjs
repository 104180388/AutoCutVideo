import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { describe, it } from "node:test";
import {
  classifyChatError,
  extractGroqUsageMetrics,
  formatChatLogLine,
  resolveChatLogPath,
  sanitizeLogText,
  writeChatLog,
} from "../src/lib/chatLogger.ts";

describe("chatLogger", () => {
  it("resolves logs/chatbot.log under project root", () => {
    const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "autocut-chatlog-root-"));
    try {
      const logPath = resolveChatLogPath(tmpRoot);
      assert.equal(logPath, path.join(tmpRoot, "logs", "chatbot.log"));
    } finally {
      fs.rmSync(tmpRoot, { recursive: true, force: true });
    }
  });

  it("classifies rate limit, auth, context length, server, and network errors cleanly", () => {
    assert.equal(
      classifyChatError({
        status: 400,
        errorBody:
          '{"error":{"message":"Tool choice is none, but model called a tool","code":"tool_use_failed"}}',
      }),
      "TOOL_USE_FAILED"
    );
    assert.equal(
      classifyChatError({ status: 429, errorBody: '{"error":{"code":"rate_limit_exceeded"}}' }),
      "RATE_LIMIT"
    );
    assert.equal(
      classifyChatError({ status: 401, errorBody: '{"error":{"message":"Invalid API Key"}}' }),
      "API_KEY_ERROR"
    );
    assert.equal(
      classifyChatError({ status: 413, errorBody: '{"error":{"message":"context_length_exceeded"}}' }),
      "CONTEXT_LIMIT"
    );
    assert.equal(classifyChatError({ status: 503, errorBody: "Service Unavailable" }), "SERVER_ERROR");
    assert.equal(
      classifyChatError({ error: new DOMException("The operation was aborted due to timeout", "TimeoutError") }),
      "TIMEOUT"
    );
    assert.equal(
      classifyChatError({ error: new DOMException("Aborted", "AbortError") }),
      "TIMEOUT"
    );
    assert.equal(classifyChatError({ error: new TypeError("fetch failed") }), "NETWORK_ERROR");
  });

  it("extracts token usage, reasoning tokens, finish_reason, and Groq rate-limit headers", () => {
    const headers = new Headers({
      "x-ratelimit-remaining-requests": "995",
      "x-ratelimit-remaining-tokens": "6800",
    });
    const metrics = extractGroqUsageMetrics(
      {
        choices: [{ finish_reason: "length", message: { content: "Đang giải thích..." } }],
        usage: {
          prompt_tokens: 410,
          completion_tokens: 2048,
          total_tokens: 2458,
          completion_tokens_details: { reasoning_tokens: 900 },
        },
      },
      headers
    );

    assert.equal(metrics.finishReason, "length");
    assert.equal(metrics.truncated, true);
    assert.equal(metrics.promptTokens, 410);
    assert.equal(metrics.completionTokens, 2048);
    assert.equal(metrics.reasoningTokens, 900);
    assert.equal(metrics.totalTokens, 2458);
    assert.equal(metrics.remainingRequests, "995");
    assert.equal(metrics.remainingTokens, "6800");
  });

  it("sanitizes newlines and redacts Groq/Bearer API keys before writing logs", () => {
    const dirty = "Authorization: Bearer gsk_secret1234567890abcdef\nLine 2\tExtra";
    const cleaned = sanitizeLogText(dirty, 120);
    assert.equal(cleaned.includes("\n"), false);
    assert.equal(cleaned.includes("gsk_secret1234567890abcdef"), false);
    assert.match(cleaned, /\[REDACTED\]/);
  });

  it("appends single-line backend-style log entries to logs/chatbot.log and rotates oversized files", () => {
    const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "autocut-chatlog-write-"));
    try {
      const logPath = resolveChatLogPath(tmpRoot);
      const line = formatChatLogLine("INFO", "CHAT-DONE #abc123", "status=OK model=openai/gpt-oss-20b");
      assert.match(line, /^\d{4}-\d{2}-\d{2}T.* - AutoCut\.Chatbot - INFO - \[CHAT-DONE #abc123\] status=OK/);

      writeChatLog("INFO", "CHAT-REQ #abc123", 'video="Bai01.mp4" segments=4', {
        projectRoot: tmpRoot,
        echoConsole: false,
      });
      writeChatLog("WARN", "CHAT-TRUNCATED #abc123", "finish=length total=2458", {
        projectRoot: tmpRoot,
        echoConsole: false,
      });

      const content = fs.readFileSync(logPath, "utf-8");
      assert.match(content, /AutoCut\.Chatbot - INFO - \[CHAT-REQ #abc123\]/);
      assert.match(content, /AutoCut\.Chatbot - WARN - \[CHAT-TRUNCATED #abc123\]/);

      // Trigger atomic rename rotation with a tiny maxBytes threshold
      for (let i = 0; i < 10; i++) {
        writeChatLog("INFO", `CHAT-BURST #${i}`, "x".repeat(80), {
          projectRoot: tmpRoot,
          echoConsole: false,
          maxBytes: 400,
        });
      }
      const stat = fs.statSync(logPath);
      assert.ok(stat.size <= 600, `Expected rotated log file to stay bounded, got ${stat.size} bytes`);
      const archivePath = `${logPath}.1`;
      assert.equal(fs.existsSync(archivePath), true, "Atomic rename rotation should archive previous log into .1 file");
      assert.ok(fs.statSync(archivePath).size > 0, "Archived log file should retain prior entries");
    } finally {
      fs.rmSync(tmpRoot, { recursive: true, force: true });
    }
  });

  it("/api/chat route logs requests, token truncation, fallbacks, and failures via chatLogger", () => {
    const routeSrc = fs.readFileSync(
      path.resolve(import.meta.dirname, "..", "src/app/api/chat/route.ts"),
      "utf-8"
    );
    assert.match(routeSrc, /writeChatLog/);
    assert.match(routeSrc, /classifyChatError/);
    assert.match(routeSrc, /extractGroqUsageMetrics/);
    assert.match(routeSrc, /CHAT-REQ/);
    assert.match(routeSrc, /CHAT-TRUNCATED/);
    assert.match(routeSrc, /CHAT-DONE/);
    assert.match(routeSrc, /CHAT-FAILED/);
    assert.match(routeSrc, /TOOL_USE_FAILED/);

    const loggerSrc = fs.readFileSync(
      path.resolve(import.meta.dirname, "..", "src/lib/chatLogger.ts"),
      "utf-8"
    );
    assert.match(loggerSrc, /fs\.renameSync\(/);
    assert.doesNotMatch(
      loggerSrc,
      /fs\.rmSync\(backupPath/,
      "rotateLogIfNeeded must rely on atomic renameSync without deleting .1 beforehand"
    );
  });
});
