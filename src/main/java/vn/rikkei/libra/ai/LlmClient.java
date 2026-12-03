package vn.rikkei.libra.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import vn.rikkei.libra.common.BusinessException;

/**
 * Gọi API Chat Completions kiểu OpenAI bằng java.net.http.HttpClient.
 * Tự động đọc cấu hình từ llm.* và xử lý timeout, HTTP 429 (Retry-After tối đa 3 giây), lỗi mạng.
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final long MAX_RETRY_AFTER_MS = 3_000L;
    private static final long DEFAULT_RETRY_AFTER_MS = 1_000L;

    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final HttpClient httpClient;

    public LlmClient(
            ObjectMapper objectMapper,
            @Value("${llm.base-url}") String baseUrl,
            @Value("${llm.api-key:}") String apiKey,
            @Value("${llm.model}") String model,
            @Value("${llm.timeout-seconds:20}") int timeoutSeconds) {
        this.objectMapper = objectMapper;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.model = model;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .build();
    }

    public String getModel() {
        return model;
    }

    /**
     * Gửi tin nhắn system + user tới LLM và trả về nội dung choices[0].message.content.
     * Trả null nếu phản hồi HTTP 200 nhưng không có nội dung hợp lệ (để tầng trên coi là đầu ra hỏng).
     */
    public String chatCompletion(String systemPrompt, String userPrompt) {
        String payload = buildRequestPayload(systemPrompt, userPrompt);
        URI endpoint = buildEndpointUri();

        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = sendWithRateLimitRetry(request);
        if (response.statusCode() != 200) {
            log.warn("LLM trả mã HTTP {}", response.statusCode());
            throw unavailable("Dịch vụ AI tạm thời không phản hồi");
        }

        return extractAssistantContent(response.body());
    }

    private HttpResponse<String> sendWithRateLimitRetry(HttpRequest request) {
        HttpResponse<String> response = executeRequest(request);
        if (response.statusCode() == 429) {
            long delayMs = resolveRetryAfterMs(response.headers().firstValue("Retry-After"));
            log.warn("LLM trả 429 Too Many Requests, chờ {} ms rồi thử lại một lần", delayMs);
            sleepQuietly(delayMs);
            response = executeRequest(request);
        }
        return response;
    }

    private HttpResponse<String> executeRequest(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException ex) {
            log.warn("Quá thời gian chờ LLM ({}s)", timeoutSeconds);
            throw unavailable("Dịch vụ AI phản hồi quá thời gian cho phép");
        } catch (IOException ex) {
            log.warn("Không thể kết nối tới dịch vụ LLM: {}", ex.getClass().getSimpleName());
            throw unavailable("Không thể kết nối tới dịch vụ AI");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable("Yêu cầu tới dịch vụ AI bị gián đoạn");
        }
    }

    private String buildRequestPayload(String systemPrompt, String userPrompt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.2);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)
        ));
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw unavailable("Không thể tạo yêu cầu gửi dịch vụ AI");
        }
    }

    private URI buildEndpointUri() {
        try {
            return URI.create(baseUrl + "/chat/completions");
        } catch (IllegalArgumentException ex) {
            log.warn("Địa chỉ llm.base-url không hợp lệ");
            throw unavailable("Cấu hình dịch vụ AI không hợp lệ");
        }
    }

    private String extractAssistantContent(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return null;
            }
            JsonNode contentNode = choices.get(0).path("message").path("content");
            return contentNode.isTextual() ? contentNode.asText() : null;
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private long resolveRetryAfterMs(Optional<String> headerValue) {
        if (headerValue.isEmpty() || headerValue.get().isBlank()) {
            return DEFAULT_RETRY_AFTER_MS;
        }
        try {
            double seconds = Double.parseDouble(headerValue.get().trim());
            if (Double.isNaN(seconds) || Double.isInfinite(seconds)) {
                return DEFAULT_RETRY_AFTER_MS;
            }
            long millis = Math.round(seconds * 1000.0);
            return Math.max(0L, Math.min(millis, MAX_RETRY_AFTER_MS));
        } catch (NumberFormatException ex) {
            return DEFAULT_RETRY_AFTER_MS;
        }
    }

    private void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable("Yêu cầu tới dịch vụ AI bị gián đoạn");
        }
    }

    private static String normalizeBaseUrl(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String trimmed = rawUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static BusinessException unavailable(String message) {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE", message);
    }
}
