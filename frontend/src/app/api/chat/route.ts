import { NextRequest, NextResponse } from "next/server";
import { resolveEnvKey } from "@/lib/groqEnv";
import { checkRateLimit, clientIpFor } from "@/lib/rateLimit";
import {
  TIMELINE_ACTIONS_TOOL,
  buildChatSystemPrompt,
  parseGroqChatMessage,
  shouldRequireConfirmation,
  type GroqAssistantMessage,
} from "@/lib/chatActions";
import {
  classifyChatError,
  extractGroqUsageMetrics,
  sanitizeLogText,
  writeChatLog,
  type GroqUsageMetrics,
} from "@/lib/chatLogger";
import {
  isValidJwtSecret,
  sanitizeChatRequestBody,
  verifyChatAuthToken,
  type SanitizedChatMessage,
} from "@/lib/chatSecurity";

export const dynamic = "force-dynamic";

/** F06 FR-3 — body lỗi 429 thống nhất với backend Spring. */
function rateLimitedResponse(retryAfterSeconds: number, headers: Record<string, string>) {
  return NextResponse.json(
    {
      error: {
        code: "RATE_LIMITED",
        message: `Bạn đã gửi quá nhiều tin nhắn. Thử lại sau ${retryAfterSeconds} giây.`,
        details: { group: "chat", retryAfterSeconds },
      },
    },
    { status: 429, headers: { ...headers, "Retry-After": String(retryAfterSeconds) } }
  );
}

function formatTokensSummary(metrics: GroqUsageMetrics): string {
  const parts = [
    `prompt:${metrics.promptTokens ?? "?"}`,
    `completion:${metrics.completionTokens ?? "?"}`,
  ];
  if (typeof metrics.reasoningTokens === "number") {
    parts.push(`reasoning:${metrics.reasoningTokens}`);
  }
  parts.push(`total:${metrics.totalTokens ?? "?"}`);
  return parts.join(",");
}

const TOOL_RETRY_REMINDER =
  "\n\n[LƯU Ý]: Chỉ được gọi đúng tool tên `timeline_actions` (đã đăng ký) với tham số JSON hợp lệ, hoặc trả lời trực tiếp bằng tiếng Việt ngắn gọn (không viết JSON vào văn bản).";

const GROQ_FETCH_TIMEOUT_MS = 25_000;

async function callGroqChat(
  groqKey: string,
  groqModel: string,
  systemPrompt: string,
  recentMessages: SanitizedChatMessage[],
  temperature: number,
  enableTools: boolean
): Promise<Response> {
  const isGptOss = groqModel.toLowerCase().includes("gpt-oss");
  const requestPayload: Record<string, unknown> = {
    model: groqModel,
    messages: [
      { role: "system", content: systemPrompt },
      ...recentMessages.map((m) => ({ role: m.role, content: m.content })),
    ],
    temperature,
    max_tokens: isGptOss ? 2048 : 1024,
    ...(isGptOss ? { reasoning_effort: "low" } : {}),
    ...(enableTools ? { tools: [TIMELINE_ACTIONS_TOOL], tool_choice: "auto" } : {}),
  };

  return fetch("https://api.groq.com/openai/v1/chat/completions", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${groqKey}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(requestPayload),
    signal: AbortSignal.timeout(GROQ_FETCH_TIMEOUT_MS),
  });
}

export async function POST(req: NextRequest) {
  const reqId = Math.random().toString(16).slice(2, 8);
  const reqStartMs = Date.now();

  try {
    // F06 — route này dùng khoá Groq của máy chủ nên phải chặn trước khi đọc body:
    // đọc body trước là đã cho kẻ gọi tự do đốt băng thông và CPU.
    const clientIp = clientIpFor(req);
    const limit = checkRateLimit({ group: "chat", ip: clientIp });
    if (!limit.allowed) {
      writeChatLog(
        "WARN",
        `CHAT-RATE_LIMIT_LOCAL #${reqId}`,
        `ip=${sanitizeLogText(clientIp, 64)} retry_after=${limit.retryAfterSeconds}s`
      );
      return rateLimitedResponse(limit.retryAfterSeconds, limit.headers);
    }

    // F06 mở cho khách chưa đăng nhập; nếu có gửi Authorization header thì xác thực JWT
    // để chặn token giả mạo và cho phép apiFetch tự làm mới token khi hết hạn.
    let actorLabel = `guest:${sanitizeLogText(clientIp, 48)}`;
    const authHeader = req.headers.get("authorization");
    if (authHeader && authHeader.trim().length > 0) {
      const jwtSecret = resolveEnvKey(["JWT_SECRET"]);
      if (isValidJwtSecret(jwtSecret)) {
        const auth = verifyChatAuthToken(authHeader, jwtSecret);
        if (!auth.ok) {
          writeChatLog(
            "WARN",
            `CHAT-UNAUTHORIZED #${reqId}`,
            `code=${auth.code} ip=${sanitizeLogText(clientIp, 64)}`
          );
          return NextResponse.json(
            { error: "Vui lòng đăng nhập lại để tiếp tục sử dụng Trợ lý AI." },
            { status: 401 }
          );
        }
        actorLabel = `user:${auth.userId}`;
      }
    }

    let rawBody: unknown;
    try {
      rawBody = await req.json();
    } catch {
      return NextResponse.json(
        { error: "Dữ liệu JSON không hợp lệ." },
        { status: 400 }
      );
    }

    const sanitized = sanitizeChatRequestBody(rawBody);
    if (!sanitized.ok) {
      return NextResponse.json(
        { error: sanitized.error },
        { status: 400 }
      );
    }

    const { messages: recentMessages, apiKey: customKey, videoContext } = sanitized;
    const latestUserQuery =
      [...recentMessages].reverse().find((m) => m.role === "user")?.content || "";
    const systemPrompt = buildChatSystemPrompt(videoContext, latestUserQuery);

    writeChatLog(
      "INFO",
      `CHAT-REQ #${reqId}`,
      `actor=${actorLabel} video="${sanitizeLogText(videoContext?.videoTitle || "unknown", 60)}" segments=${
        videoContext?.segments?.length || 0
      } transcript=${videoContext?.transcript?.length || 0} history=${
        recentMessages.length
      } query="${sanitizeLogText(latestUserQuery, 100)}"`
    );

    const envKey = resolveEnvKey(["GROQ_API_KEY", "WHISPER_API_KEY"]);
    const groqKey = envKey || customKey;

    if (!groqKey) {
      writeChatLog(
        "ERROR",
        `CHAT-API_KEY_ERROR #${reqId}`,
        "Thieu GROQ_API_KEY va WHISPER_API_KEY trong .env"
      );
      return NextResponse.json({
        reply:
          "⚠️ Chưa tìm thấy GROQ_API_KEY trong file .env hoặc cấu hình. Bạn hãy bổ sung GROQ_API_KEY vào .env để kích hoạt Trợ lý AI nhé!",
        missingKey: true,
        provider: "Trợ lý AI",
      });
    }

    const candidateModels = [
      "openai/gpt-oss-20b",
      "openai/gpt-oss-120b",
    ];
    const failedAttempts: string[] = [];

    for (let i = 0; i < candidateModels.length; i++) {
      const groqModel = candidateModels[i];
      const hasNext = i < candidateModels.length - 1;
      const attemptStartMs = Date.now();

      try {
        let resp = await callGroqChat(
          groqKey,
          groqModel,
          systemPrompt,
          recentMessages,
          0.3,
          true
        );
        let attemptLatencyMs = Date.now() - attemptStartMs;

        if (!resp.ok) {
          let errorBody = await resp.text().catch(() => "");
          let errCode = classifyChatError({ status: resp.status, errorBody });

          if (errCode === "TOOL_USE_FAILED") {
            writeChatLog(
              "WARN",
              `CHAT-TOOL_USE_FAILED #${reqId}`,
              `model=${groqModel} http=${resp.status} latency=${attemptLatencyMs}ms retrying_tool_schema=true detail="${sanitizeLogText(
                errorBody,
                140
              )}"`
            );
            const retryStartMs = Date.now();
            resp = await callGroqChat(
              groqKey,
              groqModel,
              `${systemPrompt}${TOOL_RETRY_REMINDER}`,
              recentMessages,
              0.2,
              true
            );
            attemptLatencyMs = Date.now() - retryStartMs;
            if (!resp.ok) {
              errorBody = await resp.text().catch(() => "");
              errCode = classifyChatError({ status: resp.status, errorBody });
            }
          }

          if (!resp.ok) {
            failedAttempts.push(`${groqModel}:${errCode}(${resp.status})`);
            writeChatLog(
              "WARN",
              `CHAT-${errCode} #${reqId}`,
              `model=${groqModel} http=${resp.status} latency=${attemptLatencyMs}ms fallback_next=${hasNext} detail="${sanitizeLogText(
                errorBody,
                140
              )}"`
            );
            continue;
          }
        }

        const data = await resp.json();
        const metrics = extractGroqUsageMetrics(data, resp.headers);
        const assistantMsg = (data.choices?.[0]?.message || null) as GroqAssistantMessage | null;
        const toolCallCount = Array.isArray(assistantMsg?.tool_calls)
          ? assistantMsg.tool_calls.length
          : 0;
        const hasTextContent =
          typeof assistantMsg?.content === "string" && assistantMsg.content.trim().length > 0;

        if (!hasTextContent && toolCallCount === 0) {
          failedAttempts.push(`${groqModel}:EMPTY_CONTENT(${metrics.finishReason})`);
          writeChatLog(
            "WARN",
            `CHAT-EMPTY_CONTENT #${reqId}`,
            `model=${groqModel} finish=${metrics.finishReason} latency=${attemptLatencyMs}ms tokens=${formatTokensSummary(
              metrics
            )} fallback_next=${hasNext}`
          );
          continue;
        }

        const parsed = parseGroqChatMessage(assistantMsg, videoContext?.segments || [], {
          totalDuration: videoContext?.totalDuration,
          joinedVideos: videoContext?.joinedVideos,
          userQuery: latestUserQuery,
        });

        const hasMalformedActionPayload =
          parsed.hasMalformedToolCall ||
          (parsed.hasUnclosedActionBlock &&
            parsed.actions.length === 0 &&
            parsed.seekActions.length === 0 &&
            parsed.rejectedReasons.length === 0);

        if (hasMalformedActionPayload) {
          failedAttempts.push(`${groqModel}:MALFORMED_TOOL_CALL(${metrics.finishReason})`);
          writeChatLog(
            "WARN",
            `CHAT-MALFORMED_TOOL_CALL #${reqId}`,
            `model=${groqModel} finish=${metrics.finishReason} tool_calls=${toolCallCount} malformed_tool=${parsed.hasMalformedToolCall} unclosed_action=${parsed.hasUnclosedActionBlock} latency=${attemptLatencyMs}ms tokens=${formatTokensSummary(
              metrics
            )} fallback_next=${hasNext}`
          );
          continue;
        }

        const requiresConfirmation = shouldRequireConfirmation(
          parsed.actions,
          latestUserQuery,
          parsed.llmRequestedConfirm
        );
        const isTruncated = metrics.truncated || parsed.hasUnclosedActionBlock;

        if (isTruncated) {
          writeChatLog(
            "WARN",
            `CHAT-TRUNCATED #${reqId}`,
            `model=${groqModel} finish=${metrics.finishReason} unclosed_action=${parsed.hasUnclosedActionBlock} tokens=${formatTokensSummary(
              metrics
            )} warning="Bi cat cut do cham max_tokens"`
          );
        }

        const totalLatencyMs = Date.now() - reqStartMs;
        const actionTypes = parsed.actions.map((a) => a.type).join(",") || "none";
        const rejectedSuffix =
          parsed.rejectedReasons.length > 0
            ? ` rejected_detail="${sanitizeLogText(parsed.rejectedReasons.join(" | "), 140)}"`
            : "";

        writeChatLog(
          isTruncated || i > 0 ? "WARN" : "INFO",
          `CHAT-DONE #${reqId}`,
          `status=${isTruncated ? "TRUNCATED" : "OK"} model=${groqModel} fallback=${
            i > 0
          } tool_calls=${toolCallCount} finish=${metrics.finishReason} latency=${totalLatencyMs}ms tokens=${formatTokensSummary(
            metrics
          )} rem_req=${metrics.remainingRequests ?? "?"} rem_tok=${
            metrics.remainingTokens ?? "?"
          } actions=${parsed.actions.length}(${actionTypes}) confirm=${requiresConfirmation} seek=${
            parsed.seekActions.length
          } rejected=${parsed.rejectedReasons.length}${rejectedSuffix}`
        );

        const safeReply =
          parsed.cleanReply ||
          "Mình đã phân tích yêu cầu của bạn nhưng chưa có thao tác hợp lệ để áp dụng. Bạn thử nêu rõ phân đoạn hoặc mốc thời gian cụ thể hơn nhé!";

        return NextResponse.json({
          reply: safeReply,
          actions: parsed.actions,
          requiresConfirmation,
          seekActions: parsed.seekActions,
          rejectedReasons: parsed.rejectedReasons,
          model: groqModel,
          provider: "Trợ lý AI",
        });
      } catch (err: unknown) {
        const attemptLatencyMs = Date.now() - attemptStartMs;
        const errCode = classifyChatError({ error: err });
        const errMsg = err instanceof Error ? err.message : String(err);
        failedAttempts.push(`${groqModel}:${errCode}`);
        writeChatLog(
          "WARN",
          `CHAT-${errCode} #${reqId}`,
          `model=${groqModel} latency=${attemptLatencyMs}ms fallback_next=${hasNext} detail="${sanitizeLogText(
            errMsg,
            140
          )}"`
        );
      }
    }

    writeChatLog(
      "ERROR",
      `CHAT-FAILED #${reqId}`,
      `all_models_failed latency=${Date.now() - reqStartMs}ms attempts="${failedAttempts.join(
        " -> "
      )}"`
    );

    return NextResponse.json({
      reply:
        "Hệ thống Trợ lý AI tạm thời bận. Bạn vui lòng thử lại sau ít phút nhé!",
      provider: "Trợ lý AI",
    });
  } catch (error: unknown) {
    const errMsg = error instanceof Error ? error.message : String(error);
    writeChatLog(
      "ERROR",
      `CHAT-FATAL #${reqId}`,
      `latency=${Date.now() - reqStartMs}ms detail="${sanitizeLogText(errMsg, 160)}"`
    );
    return NextResponse.json(
      { error: error instanceof Error ? error.message : "Đã có lỗi xảy ra trong quá trình gọi AI" },
      { status: 500 }
    );
  }
}
