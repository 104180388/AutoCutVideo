package com.autocut.ai;

import com.autocut.secret.SecretCipher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Xử lý hội thoại AI phía backend với API key lấy từ DB/env thay vì để client truyền key (F07 FR-4).
 */
@Service
public class AiChatService {

    public record ChatResult(String reply, String model, String provider, boolean missingKey) {
    }

    private final AiKeyService aiKeyService;
    private final AiHttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public AiChatService(AiKeyService aiKeyService) {
        this(aiKeyService, AiHttpClient.defaultClient());
    }

    AiChatService(AiKeyService aiKeyService, AiHttpClient httpClient) {
        this.aiKeyService = aiKeyService;
        this.httpClient = httpClient;
    }

    public ChatResult chat(String rawModel, List<Map<String, Object>> messages, Map<String, Object> videoContext) {
        String provider = AiKeyService.normalizeProvider(rawModel == null || rawModel.isBlank() ? "groq" : rawModel);
        AiKeyService.ProviderSpec spec = aiKeyService.getSpec(provider);
        String key = aiKeyService.resolveKey(provider).orElse("");

        if (key.isEmpty()) {
            return new ChatResult(
                    "Chưa cấu hình API key cho " + spec.displayName()
                            + ". Quản trị viên có thể dán API key trực tiếp trong mục Quản trị Admin.",
                    null,
                    spec.displayName(),
                    true
            );
        }

        String systemPrompt = buildSystemPrompt(videoContext);
        List<Map<String, String>> sanitizedMessages = sanitizeMessages(messages);
        String preferredModel = aiKeyService.resolveModel(provider);

        return switch (provider) {
            case "groq" -> callOpenAiCompatible(
                    "https://api.groq.com/openai/v1/chat/completions",
                    key,
                    buildCandidateList(preferredModel, List.of(
                            "openai/gpt-oss-120b",
                            "llama-3.3-70b-versatile",
                            "llama-3.1-8b-instant"
                    )),
                    systemPrompt,
                    sanitizedMessages,
                    "Groq"
            );
            case "openai" -> callOpenAiCompatible(
                    "https://api.openai.com/v1/chat/completions",
                    key,
                    buildCandidateList(preferredModel, List.of("gpt-4o-mini")),
                    systemPrompt,
                    sanitizedMessages,
                    "OpenAI ChatGPT"
            );
            case "gemini" -> callGemini(
                    key,
                    buildCandidateList(preferredModel, List.of(
                            "gemini-2.5-flash",
                            "gemini-2.5-flash-lite",
                            "gemini-flash-latest"
                    )),
                    systemPrompt,
                    sanitizedMessages
            );
            case "anthropic" -> callAnthropic(
                    key,
                    preferredModel != null && !preferredModel.isBlank() ? preferredModel : "claude-3-5-sonnet-20241022",
                    systemPrompt,
                    sanitizedMessages
            );
            default -> new ChatResult("Mô hình AI được chọn chưa được hỗ trợ.", null, provider, false);
        };
    }

    private ChatResult callOpenAiCompatible(
            String endpoint,
            String apiKey,
            List<String> models,
            String systemPrompt,
            List<Map<String, String>> messages,
            String providerLabel) {

        List<Map<String, String>> fullMessages = new ArrayList<>();
        fullMessages.add(Map.of("role", "system", "content", systemPrompt));
        fullMessages.addAll(messages);

        String lastErr = "";
        for (String model : models) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("model", model);
                payload.put("messages", fullMessages);
                payload.put("temperature", 0.7);
                payload.put("max_tokens", 800);

                AiHttpClient.ResponseData res = httpClient.execute(
                        "POST",
                        endpoint,
                        Map.of(
                                "Authorization", "Bearer " + apiKey,
                                "Content-Type", "application/json"
                        ),
                        objectMapper.writeValueAsString(payload)
                );

                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    JsonNode root = objectMapper.readTree(res.body());
                    String reply = root.path("choices").path(0).path("message").path("content").asText("").trim();
                    if (!reply.isEmpty()) {
                        return new ChatResult(reply, model, providerLabel, false);
                    }
                } else {
                    lastErr = "HTTP " + res.statusCode();
                }
            } catch (Exception ex) {
                lastErr = SecretCipher.scrubSecret(ex.getMessage(), apiKey);
            }
        }
        return new ChatResult(
                "Hệ thống " + providerLabel + " tạm thời không phản hồi"
                        + (lastErr != null && !lastErr.isBlank() ? " (" + lastErr + ")" : "")
                        + ". Vui lòng kiểm tra lại API key trong Quản trị Admin hoặc đổi mô hình khác!",
                null,
                providerLabel,
                false
        );
    }

    private ChatResult callGemini(
            String apiKey,
            List<String> models,
            String systemPrompt,
            List<Map<String, String>> messages) {

        List<Map<String, Object>> contents = new ArrayList<>();
        contents.add(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", systemPrompt + "\n\n[Hãy bắt đầu hội thoại với thông tin trên]"))
        ));
        contents.add(Map.of(
                "role", "model",
                "parts", List.of(Map.of("text", "Tôi đã hiểu thông tin video và sẵn sàng hỗ trợ bạn biên tập video AutoCut!"))
        ));
        for (Map<String, String> msg : messages) {
            String role = "assistant".equals(msg.get("role")) ? "model" : "user";
            contents.add(Map.of(
                    "role", role,
                    "parts", List.of(Map.of("text", msg.getOrDefault("content", "")))
            ));
        }

        String lastErr = "";
        for (String model : models) {
            try {
                Map<String, Object> payload = Map.of(
                        "contents", contents,
                        "generationConfig", Map.of("temperature", 0.7, "maxOutputTokens", 800)
                );
                String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                        + ":generateContent";
                AiHttpClient.ResponseData res = httpClient.execute(
                        "POST",
                        url,
                        Map.of(
                                "Content-Type", "application/json",
                                "x-goog-api-key", apiKey
                        ),
                        objectMapper.writeValueAsString(payload)
                );
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    JsonNode root = objectMapper.readTree(res.body());
                    String reply = root.path("candidates").path(0).path("content").path("parts").path(0).path("text").asText("").trim();
                    if (!reply.isEmpty()) {
                        return new ChatResult(reply, model, "Google Gemini", false);
                    }
                } else {
                    lastErr = "HTTP " + res.statusCode();
                }
            } catch (Exception ex) {
                lastErr = SecretCipher.scrubSecret(ex.getMessage(), apiKey);
            }
        }
        return new ChatResult(
                "Gemini API không phản hồi"
                        + (lastErr != null && !lastErr.isBlank() ? " (" + lastErr + ")" : "")
                        + ". Vui lòng kiểm tra lại GEMINI_API_KEY trong Quản trị Admin!",
                null,
                "Google Gemini",
                false
        );
    }

    private ChatResult callAnthropic(
            String apiKey,
            String model,
            String systemPrompt,
            List<Map<String, String>> messages) {

        try {
            List<Map<String, String>> anthropicMsgs = messages.stream()
                    .map(m -> Map.of(
                            "role", "assistant".equals(m.get("role")) ? "assistant" : "user",
                            "content", m.getOrDefault("content", "")
                    ))
                    .toList();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("system", systemPrompt);
            payload.put("messages", anthropicMsgs);
            payload.put("max_tokens", 800);

            AiHttpClient.ResponseData res = httpClient.execute(
                    "POST",
                    "https://api.anthropic.com/v1/messages",
                    Map.of(
                            "x-api-key", apiKey,
                            "anthropic-version", "2023-06-01",
                            "Content-Type", "application/json"
                    ),
                    objectMapper.writeValueAsString(payload)
            );
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(res.body());
                String reply = root.path("content").path(0).path("text").asText("").trim();
                if (!reply.isEmpty()) {
                    return new ChatResult(reply, model, "Anthropic Claude AI", false);
                }
            }
            return new ChatResult(
                    "Claude AI trả về HTTP " + res.statusCode() + ". Vui lòng kiểm tra lại ANTHROPIC_API_KEY trong Quản trị Admin.",
                    null,
                    "Anthropic Claude AI",
                    false
            );
        } catch (Exception ex) {
            return new ChatResult(
                    "Không thể kết nối Anthropic Claude: " + SecretCipher.scrubSecret(ex.getMessage(), apiKey),
                    null,
                    "Anthropic Claude AI",
                    false
            );
        }
    }

    private static List<String> buildCandidateList(String preferred, List<String> fallbacks) {
        List<String> list = new ArrayList<>();
        if (preferred != null && !preferred.isBlank()) {
            list.add(preferred.trim());
        }
        for (String fb : fallbacks) {
            if (!list.contains(fb)) {
                list.add(fb);
            }
        }
        return list;
    }

    private static List<Map<String, String>> sanitizeMessages(List<Map<String, Object>> messages) {
        if (messages == null) {
            return List.of();
        }
        List<Map<String, String>> clean = new ArrayList<>();
        for (Map<String, Object> m : messages) {
            if (m == null) continue;
            String role = String.valueOf(m.getOrDefault("role", "user")).trim().toLowerCase(Locale.ROOT);
            String content = String.valueOf(m.getOrDefault("content", "")).trim();
            if (!content.isEmpty()) {
                clean.add(Map.of("role", role, "content", content));
            }
        }
        return clean;
    }

    @SuppressWarnings("unchecked")
    private static String buildSystemPrompt(Map<String, Object> videoContext) {
        StringBuilder sb = new StringBuilder();
        sb.append("Bạn là Trợ lý AI AutoCut - trợ lý biên tập video, bóc băng giọng nói và quản lý timeline chuyên nghiệp.\n");
        sb.append("Nhiệm vụ của bạn:\n");
        sb.append("1. Giải đáp thắc mắc về nội dung video, hỗ trợ tóm tắt ý chính của từng phân đoạn.\n");
        sb.append("2. Hỗ trợ người dùng thao tác phân đoạn: đề xuất gộp các phân đoạn ngắn, gợi ý vị trí tách (cắt) phân đoạn hợp lý.\n");
        sb.append("3. Luôn trả lời bằng tiếng Việt thân thiện, rõ ràng, gãy gọn, tập trung vào video đang chỉnh sửa.");

        if (videoContext == null || videoContext.isEmpty()) {
            return sb.toString();
        }

        sb.append("\n\n[DỮ LIỆU VIDEO HIỆN TẠI]:\n");
        sb.append("- Tên video: ").append(videoContext.getOrDefault("videoTitle", "Chưa đặt tên")).append('\n');
        sb.append("- Bài học: ").append(videoContext.getOrDefault("lesson", "Mặc định")).append('\n');
        Object totalDurObj = videoContext.get("totalDuration");
        if (totalDurObj instanceof Number num) {
            sb.append(String.format(Locale.US, "- Tổng thời lượng: %.1fs\n", num.doubleValue()));
        }

        Object segsObj = videoContext.get("segments");
        if (segsObj instanceof List<?> segList && !segList.isEmpty()) {
            sb.append("- Danh sách ").append(segList.size()).append(" phân đoạn hiện tại trên Timeline:");
            int i = 1;
            for (Object item : segList) {
                if (item instanceof Map<?, ?> seg) {
                    sb.append("\n  #").append(i++)
                            .append(" [").append(seg.get("start")).append("s -> ").append(seg.get("end")).append("s]: \"")
                            .append(seg.get("topic")).append('"');
                }
            }
        }

        Object transObj = videoContext.get("transcript");
        if (transObj instanceof List<?> sentList && !sentList.isEmpty()) {
            sb.append("\n- Bóc băng transcript (").append(sentList.size()).append(" câu thoại tiêu biểu):");
            int limit = Math.min(15, sentList.size());
            for (int i = 0; i < limit; i++) {
                Object item = sentList.get(i);
                if (item instanceof Map<?, ?> sent) {
                    sb.append("\n  [").append(sent.get("start")).append("s - ").append(sent.get("end")).append("s] ")
                            .append(sent.get("text"));
                }
            }
            if (sentList.size() > 15) {
                sb.append("\n  ... và ").append(sentList.size() - 15).append(" câu thoại khác.");
            }
        }
        return sb.toString();
    }
}
