import { NextRequest, NextResponse } from "next/server";
import { resolveEnvKey } from "@/lib/groqEnv";
import {
  buildChatSystemPrompt,
  parseChatActionsResponse,
  type ChatVideoContext,
} from "@/lib/chatActions";
import {
  classifyChatError,
  extractGroqUsageMetrics,
  sanitizeLogText,
  writeChatLog,
  type GroqUsageMetrics,
} from "@/lib/chatLogger";

export const dynamic = "force-dynamic";

interface ChatMessage {
  role: "system" | "user" | "assistant";
  content: string;
}

interface ChatRequestBody {
  messages: ChatMessage[];
  apiKey?: string;
  videoContext?: ChatVideoContext;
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

export async function POST(req: NextRequest) {
  const reqId = Math.random().toString(16).slice(2, 8);
  const reqStartMs = Date.now();

  try {
    const body = (await req.json()) as ChatRequestBody;
    const { messages, apiKey: customKey, videoContext } = body;

    if (!messages || messages.length === 0) {
      return NextResponse.json(
        { error: "Tin nhắn không được để trống" },
        { status: 400 }
      );
    }

    const recentMessages = messages.slice(-12);
    const latestUserQuery =
      [...recentMessages].reverse().find((m) => m.role === "user")?.content || "";
    const systemPrompt = buildChatSystemPrompt(videoContext, latestUserQuery);

    writeChatLog(
      "INFO",
      `CHAT-REQ #${reqId}`,
      `video="${sanitizeLogText(videoContext?.videoTitle || "unknown", 60)}" segments=${
        videoContext?.segments?.length || 0
      } transcript=${videoContext?.transcript?.length || 0} history=${
        recentMessages.length
      } query="${sanitizeLogText(latestUserQuery, 100)}"`
    );

    const groqKey =
      customKey || resolveEnvKey(["GROQ_API_KEY", "WHISPER_API_KEY"]);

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
      "llama-3.3-70b-versatile",
      "llama-3.1-8b-instant",
    ];
    const failedAttempts: string[] = [];

    for (let i = 0; i < candidateModels.length; i++) {
      const groqModel = candidateModels[i];
      const hasNext = i < candidateModels.length - 1;
      const attemptStartMs = Date.now();

      try {
        const isGptOss = groqModel.toLowerCase().includes("gpt-oss");
        const requestPayload: Record<string, unknown> = {
          model: groqModel,
          messages: [
            { role: "system", content: systemPrompt },
            ...recentMessages.map((m) => ({ role: m.role, content: m.content })),
          ],
          temperature: 0.4,
          max_tokens: isGptOss ? 2048 : 1024,
        };
        if (isGptOss) {
          requestPayload.reasoning_effort = "low";
        }

        const resp = await fetch("https://api.groq.com/openai/v1/chat/completions", {
          method: "POST",
          headers: {
            Authorization: `Bearer ${groqKey}`,
            "Content-Type": "application/json",
          },
          body: JSON.stringify(requestPayload),
        });

        const attemptLatencyMs = Date.now() - attemptStartMs;

        if (!resp.ok) {
          const errorBody = await resp.text().catch(() => "");
          const errCode = classifyChatError({ status: resp.status, errorBody });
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

        const data = await resp.json();
        const metrics = extractGroqUsageMetrics(data, resp.headers);
        const reply = data.choices?.[0]?.message?.content?.trim();

        if (!reply) {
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

        const parsed = parseChatActionsResponse(reply, videoContext?.segments || [], {
          totalDuration: videoContext?.totalDuration,
        });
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
          } finish=${metrics.finishReason} latency=${totalLatencyMs}ms tokens=${formatTokensSummary(
            metrics
          )} rem_req=${metrics.remainingRequests ?? "?"} rem_tok=${
            metrics.remainingTokens ?? "?"
          } actions=${parsed.actions.length}(${actionTypes}) seek=${
            parsed.seekActions.length
          } rejected=${parsed.rejectedReasons.length}${rejectedSuffix}`
        );

        return NextResponse.json({
          reply: parsed.cleanReply || reply,
          actions: parsed.actions,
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
